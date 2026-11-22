package com.platform.migrationservice.migration.confluence;

import com.platform.migrationservice.migration.MigrationJobService;
import com.platform.migrationservice.migration.MigrationRecoveryService;
import com.platform.migrationservice.migration.confluence.dc.ConfluenceDcDiscoveryService;
import com.platform.migrationservice.migration.confluence.restriction.FakeMigrationPrincipalResolver;
import com.platform.migrationservice.migration.dto.MigrationItemSelection;
import com.platform.migrationservice.migration.dto.MigrationItemsAffected;
import com.platform.migrationservice.migration.model.MigrationItemStatus;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.verify.MigrationReconciliationService;
import com.platform.migrationservice.migration.worker.MigrationWorker;
import com.platform.migrationservice.permission.FakePermissionClient;
import com.platform.migrationservice.permission.SpaceAction;
import com.platform.migrationservice.support.TestLedger;
import com.platform.migrationservice.wiki.FakeWikiImportServer;
import com.platform.migrationservice.wiki.WikiImportTestSupport;
import com.platform.migrationservice.wiki.WikiUploadClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
 * W5 — 대조 리포트(원본·원장·위키 3열, 키셋 병합)와 데드레터 재시도·건너뛰기(AC-5.2·AC-5.3).
 */
@SpringBootTest(properties = {"platform.migration.dc.history-versions=0", "platform.migration.worker.max-attempts=1"})
@ActiveProfiles("test")
class ConfluenceDcReconciliationTest extends WikiImportTestSupport {

    private static final long ADMIN = 11L;
    private static final Instant NOW = Instant.parse("2026-11-23T09:00:00Z");

    @Autowired JdbcTemplate jdbc;
    @Autowired MigrationWorker worker;
    @Autowired MigrationJobService migrations;
    @Autowired MigrationRecoveryService recovery;
    @Autowired MigrationReconciliationService reconciliation;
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
    void 대조_리포트는_원본_원장_위키가_맞으면_설명되고_위키에서_첨부가_사라지면_차이와_이슈로_나온다() {
        MigrationJob job = run();

        MigrationReconciliationService.Report report = reconciliation.runNow(job.getId());
        assertThat(report.status()).isEqualTo("READY");
        assertThat(report.explained()).isTrue();
        assertThat(report.rows()).extracting(MigrationReconciliationService.Row::metric)
                .containsExactly("PAGES", "ATTACHMENTS", "BYTES");
        MigrationReconciliationService.Row pages = report.rows().get(0);
        assertThat(pages.source()).isEqualTo(3);
        assertThat(pages.wiki()).isEqualTo(3);
        assertThat(report.rows().get(1).wiki()).isEqualTo(report.rows().get(1).ledgerDone()).isPositive();

        FakeWikiImportServer.FakePage root = wiki.pageTitled("서비스 운영 가이드");
        wiki.removeAttachment(root.id, "topology.png");
        MigrationReconciliationService.Report after = reconciliation.runNow(job.getId());

        assertThat(after.gapCount()).isEqualTo(1);
        assertThat(after.explained()).isFalse();
        assertThat(after.rows().get(1).gap()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_issue WHERE job_id = ? AND code = ?",
                Long.class, job.getId(), MigrationReconciliationService.GAP)).isEqualTo(1);
        assertThat(reconciliation.csv(after)).startsWith("metric,source,ledgerDone").contains("ATTACHMENTS,");
    }

    @Test
    void 데드레터는_코드로_골라_다시_돌리고_건너뛰면_경고와_함께_완료된다() {
        // 위키가 문서 생성을 한 번 거부한다(4xx) — max-attempts=1이라 그 항목은 데드레터.
        wiki.failNextWith(400, "/pages");
        MigrationJob job = start();
        worker.drain(job.getId(), 100, () -> NOW);
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.FAILED);
        String code = jdbc.queryForObject("SELECT last_error_code FROM migration_item WHERE job_id = ? AND status = "
                + "'DEAD_LETTER' LIMIT 1", String.class, job.getId());

        // 끝난 잡이라 원본 토큰은 파기됐다 — 다시 넣어야 재시도할 수 있다.
        assertThatThrownBy(() -> recovery.retry(ADMIN, job.getId(),
                new MigrationItemSelection(null, new MigrationItemSelection.Filter(code, null), null)))
                .hasMessageContaining("원본 자격증명");
        recovery.replaceCredentials(ADMIN, job.getId(), "test-token");
        MigrationItemsAffected retried = recovery.retry(ADMIN, job.getId(),
                new MigrationItemSelection(null, new MigrationItemSelection.Filter(code, null), null));
        assertThat(retried.affected()).isEqualTo(1);
        assertThat(retried.jobStatus()).isEqualTo("RUNNING");
        worker.drain(job.getId(), 100, () -> NOW);
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
        assertThat(wiki.pages()).hasSize(3);
    }

    @Test
    void 건너뛰기는_사유가_필요하고_남은_데드레터가_없으면_실패를_경고와_함께_완료로_고친다() {
        wiki.failNextWith(400, "/pages");
        MigrationJob job = start();
        worker.drain(job.getId(), 100, () -> NOW);
        Long dead = jdbc.queryForObject("SELECT id FROM migration_item WHERE job_id = ? AND status = 'DEAD_LETTER'",
                Long.class, job.getId());

        assertThatThrownBy(() -> recovery.skip(ADMIN, job.getId(), new MigrationItemSelection(List.of(dead), null, null)))
                .isInstanceOf(IllegalArgumentException.class);
        MigrationItemsAffected skipped = recovery.skip(ADMIN, job.getId(),
                new MigrationItemSelection(List.of(dead), null, "원본에서 폐기 예정 문서"));

        assertThat(skipped.affected()).isEqualTo(1);
        assertThat(skipped.jobStatus()).isEqualTo("COMPLETED_WITH_WARNINGS");
        assertThat(jdbc.queryForObject("SELECT skip_reason FROM migration_item WHERE job_id = ? AND id = ?",
                String.class, job.getId(), dead)).isEqualTo("원본에서 폐기 예정 문서");
        assertThat(jdbc.queryForObject("SELECT status FROM migration_item WHERE job_id = ? AND id = ?",
                String.class, job.getId(), dead)).isEqualTo(MigrationItemStatus.SKIPPED.name());
    }

    private MigrationJob run() {
        MigrationJob job = start();
        worker.drain(job.getId(), 100, () -> NOW);
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
        return job;
    }

    private MigrationJob start() {
        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.CONFLUENCE_DC, "127.0.0.1", spaceId, ADMIN,
                MigrationJobMode.IMPORT));
        sources.save(MigrationSource.of(job.getId(), dc.baseUrl(), "ENG", "test-token"));
        discovery.discover(job.getId(), NOW);
        migrations.start(ADMIN, job.getId(), NOW);
        return job;
    }
}
