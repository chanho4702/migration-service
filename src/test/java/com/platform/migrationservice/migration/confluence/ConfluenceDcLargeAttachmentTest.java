package com.platform.migrationservice.migration.confluence;

import com.platform.migrationservice.fixture.synthetic.SyntheticBytes;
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
import com.platform.migrationservice.migration.staging.StagingVolume;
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

import java.nio.file.Files;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * W2 — 100MB를 넘는 DC 첨부가 거부되지 않고(예전 상한·byte[] 경로 제거) 스트림으로 스풀돼 업로드 세션으로
 * 끝까지 간다. 원본은 가짜 DC가 생성 스트림으로 흘린다.
 */
@SpringBootTest(properties = "platform.migration.dc.history-versions=0")
@ActiveProfiles("test")
class ConfluenceDcLargeAttachmentTest extends WikiImportTestSupport {

    private static final long ADMIN = 11L;
    private static final Instant NOW = Instant.parse("2026-11-23T09:00:00Z");
    private static final long SIZE = 220L * 1024 * 1024 + 99;

    @Autowired JdbcTemplate jdbc;
    @Autowired MigrationWorker worker;
    @Autowired MigrationJobService migrations;
    @Autowired ConfluenceDcDiscoveryService discovery;
    @Autowired MigrationJobRepository jobs;
    @Autowired MigrationSourceRepository sources;
    @Autowired FakePermissionClient permissions;
    @Autowired FakeMigrationPrincipalResolver principals;
    @Autowired WikiUploadClient uploads;
    @Autowired StagingVolume staging;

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
    void 이백_MB_첨부도_스트림으로_업로드_세션을_거쳐_옮겨진다() throws Exception {
        wiki.partSizeBytes = 32L * 1024 * 1024;
        dc.putPage("10001", "대용량 첨부 문서", null,
                "<p><ac:link><ri:attachment ri:filename=\"disk.img\"/></ac:link></p>", 4, List.of(),
                List.of(FakeConfluenceDcServer.generated("disk.img", SIZE)),
                FakeConfluenceDcServer.FakeRestrictions.none());
        dc.removePage("10002");
        dc.removePage("10003");
        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.CONFLUENCE_DC, "127.0.0.1", spaceId, ADMIN,
                MigrationJobMode.IMPORT));
        sources.save(MigrationSource.of(job.getId(), dc.baseUrl(), "ENG", "test-token"));

        discovery.discover(job.getId(), NOW);
        migrations.start(ADMIN, job.getId(), NOW);
        worker.drain(job.getId(), 100, () -> NOW);

        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
        FakeWikiImportServer.FakePage page = wiki.pageTitled("대용량 첨부 문서");
        assertThat(page.attachment("disk.img")).get().satisfies(a -> {
            assertThat(a.size).isEqualTo(SIZE);
            assertThat(a.checksum).isEqualTo(SyntheticBytes.sha256(FakeConfluenceDcServer.generatedSeed("disk.img"), SIZE));
        });
        assertThat(wiki.sessionsCreated()).isEqualTo(1);
        assertThat(wiki.partLog).hasSize(7);
        // 본문 참조가 위키 주소로 바뀌었고, 스풀은 확정 뒤 지워졌다.
        assertThat(page.content).doesNotContain("attachment:disk.img");
        try (var files = Files.walk(staging.dir().resolve("blobs").resolve(String.valueOf(job.getId())))) {
            assertThat(files.filter(Files::isRegularFile)).isEmpty();
        }
        assertThat(jdbc.queryForObject("SELECT status FROM migration_blob WHERE job_id = ?", String.class, job.getId()))
                .isEqualTo("COMPLETED");
    }
}
