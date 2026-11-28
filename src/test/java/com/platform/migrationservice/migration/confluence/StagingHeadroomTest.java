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
import com.platform.migrationservice.migration.staging.StagingVolume;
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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Codex 77 — 첨부 스풀이 스테이징을 "상한 − 머리 몫"까지 채워도, 진행 중 항목의 작은 제어 산출물(스냅샷·IR·manifest·
 * 마크다운)은 머리 몫으로 써져 항목이 끝난다(첨부 예약 때문에 시도 수 없는 대기로 잡이 영원히 멈추지 않는다).
 */
@SpringBootTest(properties = {"platform.migration.dc.history-versions=0",
        "platform.migration.staging-max-bytes=536870912",          // 512MiB
        "platform.migration.staging-control-headroom-ratio=0.1",   // 머리 몫 51.2MiB
        "platform.migration.staging-control-headroom-min-bytes=0"})
@ActiveProfiles("test")
class StagingHeadroomTest extends WikiImportTestSupport {

    private static final long ADMIN = 11L;
    private static final Instant NOW = Instant.parse("2026-11-29T09:00:00Z");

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
    private long held;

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
        dc.putPage("10001", "서비스 운영 가이드", null, "<p>본문</p>", 3, List.of(), List.of(),
                FakeConfluenceDcServer.FakeRestrictions.none());
        dc.removePage("10002");
        dc.removePage("10003");
    }

    @AfterEach
    void tearDown() {
        staging.release(held);
        dc.stop();
    }

    @Test
    void 첨부가_상한_빼기_머리_몫까지_차도_제어_산출물은_머리_몫으로_써져_항목이_끝난다() {
        // 다른 첨부 스풀들이 첨부 몫을 다 잡았다(상한 − 머리 몫 − 이미 추적 중인 바이트).
        held = staging.maxBytes() - staging.controlHeadroom() - staging.trackedBytes() - staging.reservedBytes();
        assertThat(staging.tryReserve(held)).isTrue();
        assertThat(staging.tryReserve(1)).as("첨부 몫은 꽉 찼다").isFalse();

        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.CONFLUENCE_DC, "127.0.0.1", spaceId, ADMIN,
                MigrationJobMode.IMPORT));
        sources.save(MigrationSource.of(job.getId(), dc.baseUrl(), "ENG", "test-token"));
        discovery.discover(job.getId(), NOW);
        migrations.start(ADMIN, job.getId(), NOW);
        worker.drain(job.getId(), 100, () -> NOW);

        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
        assertThat(wiki.pageTitled("서비스 운영 가이드")).isNotNull();
    }
}
