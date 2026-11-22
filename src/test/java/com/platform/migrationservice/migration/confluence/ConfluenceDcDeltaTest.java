package com.platform.migrationservice.migration.confluence;

import com.platform.migrationservice.migration.MigrationJobService;
import com.platform.migrationservice.migration.MigrationRecoveryService;
import com.platform.migrationservice.migration.confluence.dc.ConfluenceDcDiscoveryService;
import com.platform.migrationservice.migration.confluence.restriction.FakeMigrationPrincipalResolver;
import com.platform.migrationservice.migration.delta.MigrationDeltaService;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationJobOptions;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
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
 * W6 — 델타(AC-6.1): 바뀐 문서만 다시 돌고(원본 호출이 1차보다 훨씬 적다), 원본에서 사라진 문서는 2회 연속
 * 못 봤을 때만 후보가 되며 기본은 보고만, 삭제 전파가 켜진 잡은 승인 후 위키 휴지통으로, 사람이 복원한 문서는
 * 다음 델타가 다시 지우지 않는다(E-2.13).
 */
@SpringBootTest(properties = {"platform.migration.dc.history-versions=0", "platform.migration.dc.page-size=50"})
@ActiveProfiles("test")
class ConfluenceDcDeltaTest extends WikiImportTestSupport {

    private static final long ADMIN = 11L;
    private static final Instant NOW = Instant.parse("2026-11-23T09:00:00Z");

    @Autowired JdbcTemplate jdbc;
    @Autowired MigrationWorker worker;
    @Autowired MigrationJobService migrations;
    @Autowired MigrationDeltaService delta;
    @Autowired MigrationRecoveryService recovery;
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
        dc.seedGenerated(100);
    }

    @AfterEach
    void tearDown() {
        dc.stop();
    }

    @Test
    void 바뀐_문서만_다시_돌고_사라진_문서는_두_번_연속_못_봐야_후보가_되며_기본은_보고만_한다() {
        MigrationJob job = full("REPORT");
        int fullRequests = dc.requestCount();
        String changedId = "1000007";
        long changedPage = wiki.pages().stream().filter(p -> p.title.equals("생성 문서 7")).findFirst().orElseThrow().id;
        int revisionsBefore = wiki.page(changedPage).revisions.size();

        dc.updatePage(changedId, "생성 문서 7", "<p>원본에서 고쳤다</p>", 2);
        dc.removePage("1000099");
        dc.resetCounters();
        deltaRun(job);

        int deltaRequests = dc.requestCount();
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
        assertThat(wiki.page(changedPage).revisions).hasSize(revisionsBefore + 1);
        assertThat(wiki.page(changedPage).content).contains("원본에서 고쳤다");
        // 1차는 문서마다 원본을 여러 번 부른다. 델타는 목록 + 바뀐 문서 하나다.
        assertThat(deltaRequests).isLessThan(fullRequests / 10);
        // 한 번 못 본 것으로는 후보가 아니다.
        assertThat(delta.candidates(ADMIN, job.getId(), null, 100).items()).isEmpty();

        deltaRun(job);

        MigrationDeltaService.CandidatePage page = delta.candidates(ADMIN, job.getId(), null, 100);
        assertThat(page.items()).singleElement().satisfies(c -> {
            assertThat(c.externalObjectId()).isEqualTo("1000099");
            assertThat(c.status()).isEqualTo("PENDING");
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_issue WHERE job_id = ? AND code = ?",
                Long.class, job.getId(), MigrationDeltaService.SOURCE_DELETED)).isEqualTo(1);
        // 기본은 보고만 — 승인하려 하면 409.
        assertThatThrownBy(() -> delta.approve(ADMIN, job.getId(), null, true, false))
                .hasMessageContaining("보고만");
        assertThat(delta.runs(ADMIN, job.getId())).extracting(MigrationDeltaService.Run::type)
                .containsExactly("DELTA", "DELTA", "FULL");
    }

    @Test
    void 삭제_전파를_켠_잡은_승인하면_휴지통으로_보내고_사람이_복원하면_다시_지우지_않는다() {
        MigrationJob job = full("TRASH");
        dc.removePage("1000098");
        deltaRun(job);
        deltaRun(job);
        MigrationDeltaService.Candidate candidate = delta.candidates(ADMIN, job.getId(), null, 100).items().get(0);

        MigrationDeltaService.Approval approval = delta.approve(ADMIN, job.getId(), List.of(candidate.id()), false, false);

        assertThat(approval.trashed()).isEqualTo(1);
        FakeWikiImportServer.FakePage trashed = wiki.page(candidate.targetPageId());
        assertThat(trashed.trashed).isTrue();

        wiki.restore(trashed.id);
        deltaRun(job);

        assertThat(delta.candidates(ADMIN, job.getId(), null, 100).items()).singleElement()
                .satisfies(c -> assertThat(c.status()).isEqualTo("RESTORED"));
        assertThat(wiki.page(trashed.id).trashed).isFalse();
    }

    private MigrationJob full(String propagateDeletes) {
        MigrationJob job = MigrationJob.create(MigrationProvider.CONFLUENCE_DC, "127.0.0.1", spaceId, ADMIN,
                MigrationJobMode.IMPORT);
        job.applyOptions(new MigrationJobOptions(0, "LATEST", true, propagateDeletes, false, null).toJson());
        job = jobs.save(job);
        sources.save(MigrationSource.of(job.getId(), dc.baseUrl(), "ENG", "test-token"));
        discovery.discover(job.getId(), NOW);
        migrations.start(ADMIN, job.getId(), NOW);
        worker.drain(job.getId(), 10_000, () -> NOW);
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
        return job;
    }

    private void deltaRun(MigrationJob job) {
        delta.startDelta(ADMIN, job.getId(), NOW, true);
        worker.drain(job.getId(), 10_000, () -> NOW);
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
    }
}
