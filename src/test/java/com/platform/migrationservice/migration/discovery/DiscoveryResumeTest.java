package com.platform.migrationservice.migration.discovery;

import com.platform.migrationservice.migration.confluence.FakeConfluenceDcServer;
import com.platform.migrationservice.migration.ledger.MigrationCounters;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.support.TestLedger;
import com.platform.migrationservice.wiki.WikiImportTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * W1 AC-1.2 — 발견은 상한 없이 스트리밍되고(S-22), 중간에 멈춰도 마지막 체크포인트부터 잇는다.
 * 기본 실행은 1,234페이지(목록 13묶음), @Tag("scale")은 50만 페이지를 30% 지점에서 끊는다.
 */
@SpringBootTest(properties = {"platform.migration.dc.page-size=100", "platform.migration.dc.rate-limit=100000"})
@ActiveProfiles("test")
class DiscoveryResumeTest extends WikiImportTestSupport {

    private static final Instant NOW = Instant.parse("2026-11-22T00:00:00Z");

    @Autowired JdbcTemplate jdbc;
    @Autowired MigrationDiscoveryRunner runner;
    @Autowired MigrationJobRepository jobs;
    @Autowired MigrationSourceRepository sources;
    @Autowired MigrationCounters counters;
    @Autowired com.platform.migrationservice.migration.MigrationJobService migrations;
    @Autowired com.platform.migrationservice.permission.FakePermissionClient permissions;

    private FakeConfluenceDcServer dc;

    @BeforeEach
    void setUp() throws Exception {
        TestLedger.reset(jdbc);
        dc = new FakeConfluenceDcServer();
    }

    @AfterEach
    void tearDown() {
        dc.stop();
    }

    @Test
    void 상한_없이_끝까지_담고_중단되면_체크포인트부터_잇는다() {
        resumeAfterFailure(1_234, 4);
    }

    @Test
    @Tag("scale")
    void 오십만_페이지를_30퍼센트_지점에서_끊어도_잘림_없이_정확히_담는다() {
        resumeAfterFailure(500_000, 1_500);
    }

    @Test
    void 끝난_발견을_다시_돌리면_처음부터_훑되_항목은_늘지_않는다() {
        dc.seedGenerated(250);
        MigrationJob job = job();
        runner.runNow(job.getId(), NOW);
        dc.resetCounters();

        MigrationDiscoveryRunner.Tally again = runner.runNow(job.getId(), NOW);

        assertThat(again.discovered()).isEqualTo(250);
        assertThat(again.enqueued()).isZero();
        assertThat(dc.listStarts().get(0)).isZero();
        assertThat(counters.read(job.getId()).total("PAGE")).isEqualTo(250);
    }

    private void resumeAfterFailure(int pages, int failAtListRequest) {
        dc.seedGenerated(pages);
        MigrationJob job = job();
        dc.failListRequestOnce(failAtListRequest);

        assertThatThrownBy(() -> runner.runNow(job.getId(), NOW)).isInstanceOf(MigrationStageException.class);
        assertThat(state(job)).isEqualTo("FAILED");
        long before = counters.read(job.getId()).total("PAGE");
        assertThat(before).isEqualTo((long) failAtListRequest * 100);
        // 일부만 발견한 채로는 시작할 수 없다(60 P1) — 나머지가 빠진 잡이 COMPLETED로 끝난다.
        permissions.reset();
        permissions.allow(1L, 1L, com.platform.migrationservice.permission.SpaceAction.ADMIN);
        assertThatThrownBy(() -> migrations.start(1L, job.getId(), NOW))
                .isInstanceOf(com.platform.common.error.ConflictException.class)
                .hasMessageContaining("발견이 중간에 실패");

        dc.resetCounters();
        runner.runNow(job.getId(), NOW);

        // 실패한 묶음(start = 실패 지점)부터 다시 읽었다 — 앞 묶음을 다시 긁지 않는다.
        List<Integer> starts = dc.listStarts();
        assertThat(starts.get(0)).isEqualTo(failAtListRequest * 100);
        assertThat(state(job)).isEqualTo("DONE");
        assertThat(counters.read(job.getId()).total("PAGE")).isEqualTo(pages);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_item WHERE job_id = ?", Long.class,
                job.getId())).isEqualTo(pages);
        assertThat(jdbc.queryForObject("SELECT discovered_count FROM migration_source WHERE job_id = ?",
                Integer.class, job.getId())).isEqualTo(pages);
    }

    private String state(MigrationJob job) {
        return jdbc.queryForObject("SELECT discovery_state FROM migration_job WHERE id = ?", String.class, job.getId());
    }

    private MigrationJob job() {
        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.CONFLUENCE_DC, "127.0.0.1", 1L, 1L,
                MigrationJobMode.IMPORT));
        sources.save(MigrationSource.of(job.getId(), dc.baseUrl(), "ENG", "test-token"));
        return job;
    }
}
