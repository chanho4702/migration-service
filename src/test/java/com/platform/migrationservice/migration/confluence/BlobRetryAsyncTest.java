package com.platform.migrationservice.migration.confluence;

import com.platform.migrationservice.migration.MigrationBlobRetryService;
import com.platform.migrationservice.migration.MigrationJobService;
import com.platform.migrationservice.migration.MigrationRecoveryService;
import com.platform.migrationservice.migration.confluence.dc.ConfluenceDcDiscoveryService;
import com.platform.migrationservice.migration.confluence.restriction.FakeMigrationPrincipalResolver;
import com.platform.migrationservice.migration.dto.MigrationBlobRetryRequest;
import com.platform.migrationservice.migration.dto.MigrationBlobRetryResponse;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.worker.MigrationWorker;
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

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** 첨부 재시도 대상이 많으면 202로 돌려주고 백그라운드에서 같은 키셋 배치를 돈다. */
@SpringBootTest(properties = {"platform.migration.dc.history-versions=0", "platform.migration.blob-retry.async-threshold=1",
        "platform.migration.blob-retry.batch-size=1"})
@ActiveProfiles("test")
class BlobRetryAsyncTest extends WikiImportTestSupport {

    private static final long ADMIN = 11L;
    private static final Instant NOW = Instant.parse("2026-11-24T09:00:00Z");

    @Autowired JdbcTemplate jdbc;
    @Autowired MigrationWorker worker;
    @Autowired MigrationJobService migrations;
    @Autowired MigrationRecoveryService recovery;
    @Autowired MigrationBlobRetryService blobRetry;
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
        dc.putPage("10001", "서비스 운영 가이드", null, "<p>본문</p>", 27, List.of(),
                List.of(FakeConfluenceDcServer.png("a.png"), FakeConfluenceDcServer.png("b.png")),
                FakeConfluenceDcServer.FakeRestrictions.none());
    }

    @AfterEach
    void tearDown() {
        dc.stop();
    }

    @Test
    void 대상이_많으면_202를_돌려주고_백그라운드에서_되돌린_뒤_업로드가_끝난다() throws Exception {
        // 위키가 첨부 두 건을 거부(4xx)해 데드레터가 된다.
        wiki.rawFailStatus = 400;
        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.CONFLUENCE_DC, "127.0.0.1", spaceId, ADMIN,
                MigrationJobMode.IMPORT));
        sources.save(MigrationSource.of(job.getId(), dc.baseUrl(), "ENG", "test-token"));
        discovery.discover(job.getId(), NOW);
        migrations.start(ADMIN, job.getId(), NOW);
        drain(job, 0);
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus())
                .isEqualTo(MigrationJobStatus.COMPLETED_WITH_WARNINGS);

        wiki.rawFailStatus = 0;
        recovery.replaceCredentials(ADMIN, job.getId(), "test-token");
        MigrationBlobRetryResponse response = blobRetry.retry(ADMIN, job.getId(),
                new MigrationBlobRetryRequest(null, true, null));

        assertThat(response.accepted()).isTrue();
        assertThat(response.estimated()).isEqualTo(2);
        long deadline = System.nanoTime() + 20_000_000_000L;
        while (jdbc.queryForObject("SELECT count(*) FROM migration_blob WHERE job_id = ? AND status = 'DEAD_LETTER'",
                Long.class, job.getId()) > 0 && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        drain(job, 100);

        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
        assertThat(wiki.pageTitled("서비스 운영 가이드").attachments).hasSize(2);
    }

    private void drain(MigrationJob job, long start) {
        AtomicLong tick = new AtomicLong(start);
        worker.drain(job.getId(), 500, () -> NOW.plusSeconds(3600 * tick.incrementAndGet()));
    }
}
