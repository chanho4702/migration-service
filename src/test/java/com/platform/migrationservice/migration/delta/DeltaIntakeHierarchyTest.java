package com.platform.migrationservice.migration.delta;

import com.platform.migrationservice.migration.MigrationItemIntake;
import com.platform.migrationservice.migration.discovery.DiscoveredItem;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.support.TestLedger;
import com.platform.migrationservice.wiki.WikiImportTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Codex 72 #9·#7 — 델타 intake의 계층 변경 감지와, 전역 시퀀스가 큰 잡의 삭제 감지 구간. */
@SpringBootTest
@ActiveProfiles("test")
class DeltaIntakeHierarchyTest extends WikiImportTestSupport {

    private static final Instant NOW = Instant.parse("2026-11-28T00:00:00Z");

    @Autowired JdbcTemplate jdbc;
    @Autowired MigrationItemIntake intake;
    @Autowired MigrationDeltaService delta;
    @Autowired MigrationJobRepository jobs;

    @BeforeEach
    void setUp() {
        TestLedger.reset(jdbc);
    }

    @Test
    void 순서나_부모가_바뀐_문서는_다시_돌고_부모가_바뀐_것만_이동_표시를_켠다() {
        MigrationJob job = jobWith(List.of(
                item("a", null, 0), item("b", "a", 0), item("c", "a", 1), item("d", "a", 2)));

        // b: 그대로 · c: 순서만 바뀜 · d: 루트로 이동(부모 NULL)
        int touched = intake.upsertDelta(job.getId(), 7L, List.of(
                item("a", null, 0), item("b", "a", 0), item("c", "a", 5), item("d", null, 2)));

        assertThat(touched).isEqualTo(2);
        Map<String, Map<String, Object>> rows = new java.util.HashMap<>();
        jdbc.queryForList("SELECT external_object_id, status, parent_external_id, sibling_order, last_seen_run, "
                + "move_pending "
                + "FROM migration_item WHERE job_id = ?", job.getId())
                .forEach(row -> rows.put((String) row.get("external_object_id"), row));
        assertThat(rows.get("b").get("status")).isEqualTo("COMPLETED");
        assertThat(rows.get("c").get("status")).isEqualTo("PENDING");
        assertThat(rows.get("c").get("sibling_order")).isEqualTo(5);
        assertThat(rows.get("c").get("move_pending")).isEqualTo(false);
        assertThat(rows.get("d").get("status")).isEqualTo("PENDING");
        assertThat(rows.get("d").get("parent_external_id")).isNull();
        assertThat(rows.get("d").get("move_pending")).isEqualTo(true);
        assertThat(rows.get("b").get("move_pending")).isEqualTo(false);
        assertThat(rows.values()).allSatisfy(row -> assertThat(((Number) row.get("last_seen_run")).longValue())
                .isEqualTo(7L));
    }

    @Test
    void 전역_시퀀스가_10억이어도_삭제_감지는_이_잡의_행만_훑는다() {
        jdbc.queryForObject("SELECT setval('migration_item_id_seq', 1000000000)", Long.class);
        MigrationJob job = jobWith(List.of(item("a", null, 0), item("b", null, 1)));
        jdbc.update("UPDATE migration_item SET target_page_id = id WHERE job_id = ?", job.getId());
        intake.upsertDelta(job.getId(), 1L, List.of(item("a", null, 0)));

        long started = System.nanoTime();
        delta.scanned(job.getId(), 1L, NOW, 0);
        delta.scanned(job.getId(), 1L, NOW, 0);
        // 0부터 1만 건씩 자르면 10만 번의 빈 트랜잭션이다 — 실제 행 키셋이면 몇 번이다
        assertThat(System.nanoTime() - started).isLessThan(java.util.concurrent.TimeUnit.SECONDS.toNanos(10));
        assertThat(jdbc.queryForObject("SELECT missing_streak FROM migration_item WHERE job_id = ? "
                + "AND external_object_id = 'b'", Integer.class, job.getId())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_delete_candidate WHERE job_id = ?",
                Long.class, job.getId())).isEqualTo(1);
    }

    /** 1차 실행이 끝난 상태(항목 COMPLETED)에서 델타로 다시 연 잡. */
    private MigrationJob jobWith(List<DiscoveredItem> items) {
        MigrationJob job = jobs.saveAndFlush(MigrationJob.create(MigrationProvider.CONFLUENCE_ARCHIVE,
                "wiki.example.com", 1L, 1L, MigrationJobMode.IMPORT));
        intake.upsertBatch(job.getId(), items);
        jdbc.update("UPDATE migration_item SET status = 'COMPLETED', stage = 'DONE', "
                + "lock_version = lock_version + 1 WHERE job_id = ?", job.getId());
        jdbc.update("UPDATE migration_job SET status = 'RUNNING', started_at = now(), lock_version = lock_version + 1 WHERE id = ?",
                job.getId());
        return jobs.findById(job.getId()).orElseThrow();
    }

    private static DiscoveredItem item(String id, String parent, Integer order) {
        return new DiscoveredItem(id, "1", "c".repeat(63) + id.charAt(0) % 10, "archive:page/" + id, parent, order);
    }
}
