package com.platform.migrationservice.migration.ledger;

import com.platform.migrationservice.migration.model.MigrationIssueSeverity;
import com.platform.migrationservice.migration.model.MigrationItem;
import com.platform.migrationservice.migration.model.MigrationItemStatus;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.repository.MigrationItemRepository;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.support.TestLedger;
import com.platform.migrationservice.wiki.WikiImportTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * W1 — 트리거 집계가 원장과 늘 같고(S-13), 이슈 상세는 표본 상한까지만 쌓인다(S-16), 잡 파티션이 잡과 함께
 * 생기고 사라진다(D-04).
 */
@SpringBootTest(properties = "platform.migration.issue-sample-limit=3")
@ActiveProfiles("test")
class CounterAndIssueLedgerTest extends WikiImportTestSupport {

    @Autowired JdbcTemplate jdbc;
    @Autowired MigrationCounters counters;
    @Autowired MigrationIssueRecorder issues;
    @Autowired MigrationJobRepository jobs;
    @Autowired MigrationItemRepository items;

    @BeforeEach
    void clean() {
        TestLedger.reset(jdbc);
    }

    @Test
    void 어떤_경로로_상태를_바꿔도_집계가_원장_GROUP_BY와_같다() {
        MigrationJob job = job();
        for (int i = 0; i < 30; i++) {
            items.save(MigrationItem.pending(job.getId(), "p-" + i, "1", "c".repeat(64), "ref-" + i));
        }
        // 네이티브 일괄 전이, JPA 저장, 삭제를 섞는다.
        jdbc.update("UPDATE migration_item SET status = 'DEFERRED', ready_at = now() WHERE job_id = ? AND id % 3 = 0",
                job.getId());
        jdbc.update("""
                UPDATE migration_item SET stage = 'DONE', status = 'COMPLETED', lane = 'WRITE'
                 WHERE job_id = ? AND id % 3 = 1""", job.getId());
        jdbc.update("DELETE FROM migration_item WHERE job_id = ? AND id % 5 = 0", job.getId());
        jdbc.update("UPDATE migration_item SET lease_expires_at = NULL WHERE job_id = ?", job.getId()); // 순변화 0

        List<Map<String, Object>> truth = jdbc.queryForList(
                "SELECT stage, status, count(*) AS n FROM migration_item WHERE job_id = ? GROUP BY stage, status",
                job.getId());
        MigrationCounters.Snapshot snapshot = counters.read(job.getId());
        long total = 0;
        for (Map<String, Object> row : truth) {
            long n = ((Number) row.get("n")).longValue();
            total += n;
            assertThat(snapshot.countStage("PAGE", (String) row.get("stage"),
                    MigrationItemStatus.valueOf((String) row.get("status")))).isEqualTo(n);
        }
        assertThat(snapshot.total("PAGE")).isEqualTo(total);
    }

    @Test
    void 이슈_상세는_코드별_표본_상한까지만_쌓이고_나머지는_overflow로_센다() {
        MigrationJob job = job();
        for (int i = 0; i < 10; i++) {
            MigrationItem item = items.save(MigrationItem.pending(job.getId(), "p-" + i, "1", "c".repeat(64), "r"));
            issues.record(job.getId(), item.getId(), MigrationIssueSeverity.WARNING, "AUTHOR_UNMAPPED", "page:" + i);
        }
        // 같은 항목·같은 키는 행을 늘리지 않고 발생 수만 올린다.
        Long firstItem = jdbc.queryForObject("SELECT min(item_id) FROM migration_issue WHERE job_id = ?", Long.class,
                job.getId());
        issues.record(job.getId(), firstItem, MigrationIssueSeverity.WARNING, "AUTHOR_UNMAPPED", "page:0");
        issues.record(job.getId(), null, MigrationIssueSeverity.ERROR, "LINK_FIXUP_FAILED", "job");
        issues.record(job.getId(), null, MigrationIssueSeverity.ERROR, "LINK_FIXUP_FAILED", "job");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_issue WHERE job_id = ? AND code = ?",
                Long.class, job.getId(), "AUTHOR_UNMAPPED")).isEqualTo(3);
        Map<String, Object> counter = jdbc.queryForMap(
                "SELECT rows, occurrences, overflow FROM migration_issue_counter WHERE job_id = ? AND code = ?",
                job.getId(), "AUTHOR_UNMAPPED");
        assertThat(((Number) counter.get("rows")).longValue()).isEqualTo(3);
        assertThat(((Number) counter.get("occurrences")).longValue()).isEqualTo(4);
        assertThat(((Number) counter.get("overflow")).longValue()).isEqualTo(7);
        assertThat(jdbc.queryForObject(
                "SELECT occurrence_count FROM migration_issue WHERE job_id = ? AND item_id IS NULL", Integer.class,
                job.getId())).isEqualTo(2);
    }

    @Test
    void 잡마다_파티션이_생기고_잡을_버리면_파티션째_사라진다() {
        MigrationJob job = job();
        long id = job.getId();
        assertThat(partitions(id)).containsExactlyInAnyOrder("migration_item_p" + id, "migration_issue_p" + id,
                "migration_blob_p" + id, "migration_blob_part_p" + id, "migration_archive_object_p" + id,
                "migration_archive_entry_p" + id);

        jdbc.queryForObject("SELECT migration_drop_job_partitions(?)::text", String.class, id);
        assertThat(partitions(id)).isEmpty();
    }

    private List<String> partitions(long jobId) {
        return jdbc.queryForList("""
                SELECT c.relname FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid
                 WHERE c.relname LIKE ? """, String.class, "migration_%_p" + jobId);
    }

    private MigrationJob job() {
        return jobs.save(MigrationJob.create(MigrationProvider.NOTION, "ws", 1L, 1L, MigrationJobMode.IMPORT));
    }
}
