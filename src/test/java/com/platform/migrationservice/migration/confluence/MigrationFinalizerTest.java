package com.platform.migrationservice.migration.confluence;

import com.platform.migrationservice.migration.MigrationJobService;
import com.platform.migrationservice.migration.confluence.dc.ConfluenceDcDiscoveryService;
import com.platform.migrationservice.migration.confluence.restriction.FakeMigrationPrincipalResolver;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.worker.MigrationFinalizer;
import com.platform.migrationservice.migration.worker.MigrationWorker;
import com.platform.migrationservice.migration.worker.MigrationWorkerService;
import com.platform.migrationservice.permission.FakePermissionClient;
import com.platform.migrationservice.permission.SpaceAction;
import com.platform.migrationservice.support.TestLedger;
import com.platform.migrationservice.wiki.WikiImportTestSupport;
import com.platform.migrationservice.wiki.WikiUploadClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.sql.Timestamp;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 내구성 마감(Codex 64 #2) — 항목 소진 커밋 직후 프로세스가 죽어도 마무리 단계는 원장에 남아 lease 만료 뒤 다른 노드가
 * 이어받는다. 자격증명 파기·terminal 전환은 마지막에만.
 */
@SpringBootTest(properties = "platform.migration.dc.history-versions=0")
@ActiveProfiles("test")
class MigrationFinalizerTest extends WikiImportTestSupport {

    private static final long ADMIN = 11L;
    private static final Instant NOW = Instant.parse("2026-11-24T09:00:00Z");

    @Autowired JdbcTemplate jdbc;
    @Autowired MigrationWorker worker;
    @Autowired MigrationWorkerService workerService;
    @Autowired MigrationFinalizer finalizer;
    @Autowired MigrationJobService migrations;
    @Autowired ConfluenceDcDiscoveryService discovery;
    @Autowired MigrationJobRepository jobs;
    @Autowired MigrationSourceRepository sources;
    @Autowired FakePermissionClient permissions;
    @Autowired FakeMigrationPrincipalResolver principals;
    @Autowired WikiUploadClient uploads;

    private FakeConfluenceDcServer dc;
    private long spaceId;

    @BeforeEach
    void setUp() throws Exception {
        dc = new FakeConfluenceDcServer();
        wiki.reset();
        uploads.forgetInfo();
        permissions.reset();
        principals.reset();
        TestLedger.reset(jdbc);
        spaceId = wiki.putSpace("이관 대상");
        permissions.allow(ADMIN, spaceId, SpaceAction.ADMIN);
    }

    @AfterEach
    void tearDown() {
        dc.stop();
    }

    @Test
    void 소진_직후_죽은_노드의_마무리는_lease가_끝나면_다른_노드가_이어받아_끝낸다() {
        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.CONFLUENCE_DC, "127.0.0.1", spaceId, ADMIN,
                MigrationJobMode.IMPORT));
        sources.save(MigrationSource.of(job.getId(), dc.baseUrl(), "ENG", "test-token"));
        discovery.discover(job.getId(), NOW);
        migrations.start(ADMIN, job.getId(), NOW);
        // 항목만 처리하고(마무리 구동 없이) 소진 판정 — 커밋 직후 프로세스가 죽은 상황.
        while (worker.processOne(job.getId(), () -> NOW)) {
            // drain
        }
        workerService.finalizeJobIfDrained(job.getId(), NOW);
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.RUNNING);
        assertThat(finalizer.state(job.getId()).phase()).isEqualTo("LINK_FIXUP");
        assertThat(sources.findById(job.getId()).orElseThrow().getAuthToken()).isNotNull();
        // 죽은 노드가 단계를 점유한 채였다(lease는 아직 살아 있다).
        jdbc.update("""
                UPDATE migration_job SET finalize_owner = 'dead-node', finalize_claim_token = 'dead-token',
                       finalize_lease_expires_at = ? WHERE id = ?
                """, Timestamp.from(NOW.plusSeconds(120)), job.getId());
        // 정비 루프가 다시 소진 판정을 불러도 단계를 처음으로 되돌리지 않는다.
        workerService.finalizeJobIfDrained(job.getId(), NOW);

        finalizer.sweep(NOW.plusSeconds(60));
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).as("lease가 살아 있으면 넘겨받지 않는다")
                .isEqualTo(MigrationJobStatus.RUNNING);

        finalizer.sweep(NOW.plusSeconds(600));

        MigrationJob done = jobs.findById(job.getId()).orElseThrow();
        assertThat(done.getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
        assertThat(done.getCompletedAt()).isNotNull();
        assertThat(finalizer.state(job.getId()).phase()).isNull();
        assertThat(sources.findById(job.getId()).orElseThrow().getAuthToken()).as("자격증명은 맨 끝에 파기").isNull();
        assertThat(jdbc.queryForObject("SELECT status FROM migration_reconciliation WHERE job_id = ?", String.class,
                job.getId())).isEqualTo("READY");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_run WHERE job_id = ? AND completed_at IS NULL",
                Long.class, job.getId())).isZero();
    }

    @Test
    void 취소하면_열린_실행과_도는_발견도_같은_트랜잭션에서_닫힌다() {
        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.CONFLUENCE_DC, "127.0.0.1", spaceId, ADMIN,
                MigrationJobMode.IMPORT));
        sources.save(MigrationSource.of(job.getId(), dc.baseUrl(), "ENG", "test-token"));
        discovery.discover(job.getId(), NOW);
        migrations.start(ADMIN, job.getId(), NOW);
        // 델타 발견이 도는 중이었다고 치자.
        jdbc.update("""
                UPDATE migration_job SET discovery_state = 'RUNNING', discovery_owner = 'n1', discovery_token = 't1',
                       discovery_lease_expires_at = now() + interval '5 minutes' WHERE id = ?
                """, job.getId());

        migrations.cancel(ADMIN, job.getId(), NOW);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_run WHERE job_id = ? AND completed_at IS NULL",
                Long.class, job.getId())).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM migration_run WHERE job_id = ?", String.class, job.getId()))
                .isEqualTo("CANCELLED");
        var row = jdbc.queryForMap("SELECT discovery_state, discovery_error, discovery_token, discovery_lease_expires_at "
                + "FROM migration_job WHERE id = ?", job.getId());
        assertThat(row.get("discovery_state")).isEqualTo("FAILED");
        assertThat(row.get("discovery_error")).isEqualTo("JOB_CANCELLED");
        assertThat(row.get("discovery_token")).isNull();
        assertThat(row.get("discovery_lease_expires_at")).isNull();
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.CANCELLED);
    }

    @Test
    void 마무리_중_일시정지하면_단계를_접고_재개하면_소진_판정부터_다시_마무리한다() {
        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.CONFLUENCE_DC, "127.0.0.1", spaceId, ADMIN,
                MigrationJobMode.IMPORT));
        sources.save(MigrationSource.of(job.getId(), dc.baseUrl(), "ENG", "test-token"));
        discovery.discover(job.getId(), NOW);
        migrations.start(ADMIN, job.getId(), NOW);
        while (worker.processOne(job.getId(), () -> NOW)) {
            // drain
        }
        workerService.finalizeJobIfDrained(job.getId(), NOW);

        migrations.pause(ADMIN, job.getId());
        assertThat(finalizer.state(job.getId()).phase()).isNull();
        migrations.resume(ADMIN, job.getId());
        worker.drain(job.getId(), 10, () -> NOW);

        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
    }
}
