package com.platform.migrationservice.migration.confluence;

import com.platform.migrationservice.migration.MigrationJobService;
import com.platform.migrationservice.migration.confluence.dc.ConfluenceDcDiscoveryService;
import com.platform.migrationservice.migration.confluence.restriction.FakeMigrationPrincipalResolver;
import com.platform.migrationservice.migration.model.MigrationItem;
import com.platform.migrationservice.migration.model.MigrationItemStatus;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.repository.MigrationItemRepository;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.worker.MigrationParentWait;
import com.platform.migrationservice.migration.worker.MigrationWorker;
import com.platform.migrationservice.permission.FakePermissionClient;
import com.platform.migrationservice.permission.SpaceAction;
import com.platform.migrationservice.support.TestLedger;
import com.platform.migrationservice.wiki.FakeWikiImportServer;
import com.platform.migrationservice.wiki.WikiImportTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * W1 AC-1.3 — 원본이 속도를 제한해도 데드레터 0(THROTTLED는 시도를 소모하지 않는다), 관측 요청률이 예산을
 * 넘지 않는다. 자식이 부모보다 먼저 집혀도 트리가 원본과 같다(부모 대기 DEFERRED).
 */
@SpringBootTest(properties = {
        "platform.migration.dc.page-size=1",
        "platform.migration.dc.history-versions=0",
        "platform.migration.dc.rate-limit=40",
        "platform.migration.worker.max-attempts=2",
})
@ActiveProfiles("test")
class ConfluenceDcLedgerBehaviorTest extends WikiImportTestSupport {

    private static final long ADMIN = 11L;
    private static final Instant T0 = Instant.parse("2026-11-22T09:00:00Z");

    @Autowired JdbcTemplate jdbc;
    @Autowired MigrationWorker worker;
    @Autowired MigrationJobService migrations;
    @Autowired ConfluenceDcDiscoveryService discovery;
    @Autowired MigrationJobRepository jobs;
    @Autowired MigrationItemRepository items;
    @Autowired MigrationSourceRepository sources;
    @Autowired FakePermissionClient permissions;
    @Autowired FakeMigrationPrincipalResolver principals;

    private FakeConfluenceDcServer dc;
    private Long spaceId;

    @BeforeEach
    void setUp() throws Exception {
        dc = new FakeConfluenceDcServer();
        wiki.reset();
        permissions.reset();
        principals.reset();
        TestLedger.reset(jdbc);
        spaceId = wiki.putSpace("이관 대상");
        permissions.allow(ADMIN, spaceId, SpaceAction.ADMIN);
    }

    @AfterEach
    void tearDown() {
        dc.throttleRandomly(0, 1, 0);
        dc.stop();
    }

    @Test
    void 원본이_30퍼센트_429를_줘도_데드레터_없이_끝나고_요청률이_예산_안이다() throws Exception {
        dc.seedGenerated(12);
        MigrationJob job = job();
        discovery.discover(job.getId(), T0);
        migrations.start(ADMIN, job.getId(), T0);
        dc.resetCounters();
        dc.throttleRandomly(0.3, 1, 42);

        long deadline = System.nanoTime() + Duration.ofMinutes(3).toNanos();
        while (!jobs.findById(job.getId()).orElseThrow().getStatus().isTerminal() && System.nanoTime() < deadline) {
            worker.drain(job.getId(), 1_000, Instant::now);
            Thread.sleep(100);
        }

        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
        assertThat(dc.throttledCount()).isPositive();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_item WHERE job_id = ? AND status = 'DEAD_LETTER'",
                Long.class, job.getId())).isZero();
        // 속도 제한 대기는 시도 횟수를 소모하지 않았다(max-attempts=2라 소모했다면 데드레터가 났다).
        assertThat(wiki.pageCount()).isEqualTo(12);
        assertThat(maxRequestsPerSecond(dc.requestTimes())).isLessThanOrEqualTo(40 + 40);
        assertThat(averageRate(dc.requestTimes())).isLessThanOrEqualTo(40.0);
    }

    @Test
    void 자식이_부모보다_먼저_집혀도_부모를_기다렸다가_원본_트리대로_붙는다() {
        dc.reorder(List.of("10002", "10003", "10001"));
        MigrationJob job = job();
        discovery.discover(job.getId(), T0);
        MigrationItem first = items.findAll().stream().min((a, b) -> Long.compare(a.getId(), b.getId())).orElseThrow();
        assertThat(first.getExternalObjectId()).isEqualTo("10002");
        migrations.start(ADMIN, job.getId(), T0);

        worker.drain(job.getId(), 100, () -> T0);
        MigrationItem waiting = items.findByJobIdAndSourceKey(job.getId(), MigrationItem.sourceKeyFor("10002"))
                .orElseThrow();
        assertThat(waiting.getStatus()).isEqualTo(MigrationItemStatus.DEFERRED);
        assertThat(waiting.getLastErrorCode()).isEqualTo(MigrationParentWait.PARENT_PENDING);
        assertThat(waiting.getRetryCount()).isZero();

        worker.drain(job.getId(), 100, () -> T0.plusSeconds(31));

        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
        FakeWikiImportServer.FakePage root = wiki.pageTitled("서비스 운영 가이드");
        FakeWikiImportServer.FakePage incident = wiki.pageTitled("장애 대응 절차");
        FakeWikiImportServer.FakePage recovery = wiki.pageTitled("복구 체크리스트");
        assertThat(incident.parentId).isEqualTo(root.id);
        assertThat(recovery.parentId).isEqualTo(incident.id);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_issue WHERE job_id = ? AND code = 'PARENT_NOT_FOUND'",
                Long.class, job.getId())).isZero();
    }

    private MigrationJob job() {
        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.CONFLUENCE_DC, "127.0.0.1", spaceId, ADMIN,
                MigrationJobMode.IMPORT));
        sources.save(MigrationSource.of(job.getId(), dc.baseUrl(), "ENG", "test-token"));
        return job;
    }

    private static int maxRequestsPerSecond(List<Long> times) {
        List<Long> sorted = new ArrayList<>(times);
        sorted.sort(Long::compare);
        int best = 0;
        int lo = 0;
        for (int hi = 0; hi < sorted.size(); hi++) {
            while (sorted.get(hi) - sorted.get(lo) > 1_000_000_000L) {
                lo++;
            }
            best = Math.max(best, hi - lo + 1);
        }
        return best;
    }

    private static double averageRate(List<Long> times) {
        if (times.size() < 2) {
            return 0;
        }
        List<Long> sorted = new ArrayList<>(times);
        sorted.sort(Long::compare);
        double seconds = (sorted.get(sorted.size() - 1) - sorted.get(0)) / 1e9;
        return seconds <= 0 ? 0 : (times.size() - 1) / seconds;
    }
}
