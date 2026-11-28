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
import com.platform.migrationservice.migration.verify.MigrationReconciliationService;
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
    @Autowired MigrationReconciliationService reconciliation;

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

    @Test
    void 전체_승인은_대량_가드를_먼저_세고_멈춘_APPROVED도_이어_보내며_대조는_휴지통_문서를_유실로_세지_않는다() {
        MigrationJob job = full("TRASH");
        for (int index = 90; index < 95; index++) {
            dc.removePage(String.valueOf(1000000 + index));
        }
        deltaRun(job);
        deltaRun(job);
        assertThat(delta.candidates(ADMIN, job.getId(), null, 100).items()).hasSize(5);

        // 문서 100건의 2% = 2건 — 5건 전체 승인은 확인 없이는 막힌다(아무것도 보내지 않는다)
        assertThatThrownBy(() -> delta.approve(ADMIN, job.getId(), null, true, false))
                .hasMessageContaining("대량 삭제");
        assertThat(wiki.pages().stream().filter(page -> page.trashed).count()).isZero();

        // 예전 버전이 APPROVED를 먼저 써 두고 휴지통 호출 전에 죽은 후보 — 다시 승인하면 마무리된다(Codex 63 P2)
        long stuck = delta.candidates(ADMIN, job.getId(), null, 100).items().get(0).id();
        jdbc.update("UPDATE migration_delete_candidate SET status = 'APPROVED' WHERE job_id = ? AND item_id = ?",
                job.getId(), stuck);
        MigrationDeltaService.Approval approval = delta.approve(ADMIN, job.getId(), null, true, true);
        assertThat(approval.trashed()).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_delete_candidate WHERE job_id = ? "
                + "AND status = 'TRASHED'", Long.class, job.getId())).isEqualTo(5);

        // 대조: 휴지통으로 보낸 5건은 위키에 없는 것이 맞다
        MigrationReconciliationService.Report report = reconciliation.runNow(job.getId());
        assertThat(report.gapCount()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_issue WHERE job_id = ? AND code = ?",
                Long.class, job.getId(), MigrationReconciliationService.GAP)).isZero();
    }

    @Test
    void 하트비트가_끊긴_대조는_정비_루프가_실패로_돌리고_다시_시작하면_넘겨받는다() {
        MigrationJob job = full("REPORT");
        jdbc.update("""
                INSERT INTO migration_reconciliation (job_id, status, started_at, run_token, heartbeat_at)
                VALUES (?, 'RUNNING', now() - interval '1 hour', 'dead-node', now() - interval '1 hour')
                ON CONFLICT (job_id) DO UPDATE SET status = 'RUNNING', started_at = EXCLUDED.started_at,
                       run_token = EXCLUDED.run_token, heartbeat_at = EXCLUDED.heartbeat_at
                """, job.getId()); // 잡 마무리가 이미 대조 행을 만들어 두었다(64 #2) — 그 행을 죽은 실행으로 바꾼다

        // 도는 중(하트비트 최근)이면 넘겨받지 않는다
        jdbc.update("UPDATE migration_reconciliation SET heartbeat_at = now() WHERE job_id = ?", job.getId());
        assertThat(reconciliation.reclaimStale(java.time.Instant.now())).isZero();

        jdbc.update("UPDATE migration_reconciliation SET heartbeat_at = now() - interval '1 hour' WHERE job_id = ?",
                job.getId());
        assertThat(reconciliation.reclaimStale(java.time.Instant.now())).isEqualTo(1);
        assertThat(reconciliation.latest(job.getId()).orElseThrow().status()).isEqualTo("FAILED");

        assertThat(reconciliation.runNow(job.getId()).status()).isEqualTo("READY");
        // 끊긴 실행이 뒤늦게 결과를 쓰려 해도 토큰이 달라 0행이다
        assertThat(jdbc.update("UPDATE migration_reconciliation SET status = 'FAILED' WHERE job_id = ? "
                + "AND run_token = 'dead-node'", job.getId())).isZero();
    }

    @Test
    void 델타_발견이_실패하면_소진돼도_완료가_아니라_실패로_끝난다() {
        MigrationJob job = full("REPORT");
        dc.failListRequestOnce(0);
        dc.resetCounters();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> delta.startDelta(ADMIN, job.getId(), NOW, true))
                .isInstanceOf(com.platform.migrationservice.migration.worker.MigrationStageException.class);
        worker.drain(job.getId(), 10_000, () -> NOW);

        // 원본 목록을 끝까지 못 봤다 — 원장만 보고 COMPLETED라 하지 않는다(72 #2).
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.FAILED);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_issue WHERE job_id = ? AND item_id IS NULL AND code = ?",
                Long.class, job.getId(), com.platform.migrationservice.migration.worker.MigrationWorkerService.DISCOVERY_INCOMPLETE))
                .isEqualTo(1);
    }

    @Test
    void 원본에서_옮긴_문서는_델타가_위키에서도_옮기고_부모가_먼저이며_못_옮기면_경고만_남긴다() {
        MigrationJob job = full("REPORT");
        long moved = pageOf("생성 문서 60");
        long toRoot = pageOf("생성 문서 61");
        long underNew = pageOf("생성 문서 62");
        long blocked = pageOf("생성 문서 63");
        long reordered = pageOf("생성 문서 64");
        int revisions = wiki.page(moved).revisions.size();

        dc.movePage("1000060", "1000020");
        dc.movePage("1000061", null);
        // 델타에서 새로 생긴 문서 아래로 — 새 부모가 먼저 만들어져야 옮길 수 있다
        dc.putPage("1000500", "새 부모", null, "<p>새</p>", 1, List.of(), List.of(), FakeConfluenceDcServer.FakeRestrictions.none());
        dc.movePage("1000062", "1000500");
        // 옮길 대상 부모를 사람이 위키에서 휴지통에 넣었다 — 이동은 경고로만
        dc.movePage("1000063", "1000030");
        long pageOf30 = pageOf("생성 문서 30");
        wiki.page(pageOf30).trashed = true;
        deltaRun(job);

        assertThat(wiki.page(moved).parentId).isEqualTo(pageOf("생성 문서 20"));
        assertThat(wiki.page(moved).revisions).hasSize(revisions);
        assertThat(wiki.page(toRoot).parentId).isNull();
        long newParent = pageOf("새 부모");
        assertThat(wiki.page(underNew).parentId).isEqualTo(newParent);
        assertThat(wiki.page(blocked).parentId).isEqualTo(pageOf("생성 문서 50"));
        assertThat(wiki.page(reordered).parentId).isEqualTo(pageOf("생성 문서 50"));
        // 이동 요청은 옮긴 세 문서뿐(순서가 그대로인 형제는 옮기지 않는다)
        assertThat(wiki.moves).extracting(move -> move[0]).containsExactlyInAnyOrder(moved, toRoot, underNew);
        assertThat(jdbc.queryForList("SELECT source_path FROM migration_issue WHERE job_id = ? AND code = ?",
                String.class, job.getId(), com.platform.migrationservice.migration.delta.PageMoves.NOT_APPLIED))
                .containsExactly("page:1000063");
        // 못 옮긴 문서는 데드레터가 아니다(본문은 옮겨졌다) — 표시가 남아 결말이 경고와 함께 완료가 되고(78 #2 a·b)
        assertThat(jdbc.queryForList("SELECT external_object_id || ':' || status FROM migration_item "
                + "WHERE job_id = ? AND move_pending", String.class, job.getId())).containsExactly("1000063:COMPLETED");
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus())
                .isEqualTo(MigrationJobStatus.COMPLETED_WITH_WARNINGS);

        // 사람이 부모를 휴지통에서 되살렸다 — 원본은 그대로여도 다음 델타가 남은 이동을 다시 시도해 마무리한다
        wiki.page(pageOf30).trashed = false;
        wiki.moves.clear();
        deltaRun(job);
        assertThat(wiki.page(blocked).parentId).isEqualTo(pageOf30);
        assertThat(wiki.moves).extracting(move -> move[0]).containsExactly(blocked);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_item WHERE job_id = ? AND move_pending",
                Long.class, job.getId())).isZero();
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
    }

    @Test
    void 부모가_그대로면_전체_재실행도_델타도_이동을_한_번도_부르지_않는다() {
        // 사람이 위키에서 옮긴 문서를 재실행이 되돌리지 않는다 — 이동은 원본이 옮겼을 때만
        MigrationJob first = full("REPORT");
        long page = pageOf("생성 문서 70");
        long humanParent = pageOf("생성 문서 10");
        wiki.page(page).parentId = humanParent;

        full("REPORT");
        deltaRun(first);

        assertThat(wiki.moves).isEmpty();
        assertThat(wiki.page(page).parentId).isEqualTo(humanParent);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_item WHERE move_pending", Long.class)).isZero();
    }

    @Test
    void 옮긴_문서는_move의_position으로_원본_형제_순서_자리에_들어간다() {
        // BE2 E-2.11 — move가 양쪽 형제를 1..n으로 다시 매기므로 뒤이어 /order로 원본 순번을 넣으면 엉뚱한 자리로 간다.
        // 1000060을 1000000 아래, 원본 순서로 1000010과 1000011 사이에 옮긴다(X=10·Y=11 사이의 W).
        MigrationJob job = full("REPORT");
        long w = pageOf("생성 문서 60");
        dc.movePage("1000060", "1000000");
        List<String> order = new java.util.ArrayList<>();
        for (int i = 0; i < 100; i++) {
            if (i == 60) {
                continue;
            }
            order.add(String.valueOf(1000000 + i));
            if (i == 10) {
                order.add("1000060");
            }
        }
        dc.reorder(order);
        deltaRun(job);

        long root = pageOf("생성 문서 0");
        List<String> tree = wiki.pages().stream()
                .filter(p -> !p.trashed && java.util.Objects.equals(p.parentId, root))
                .sorted(java.util.Comparator.comparingLong((FakeWikiImportServer.FakePage p) -> p.sortOrder)
                        .thenComparingLong(p -> p.id))
                .map(p -> p.title).toList();
        int at = tree.indexOf("생성 문서 60");
        assertThat(tree.subList(at - 1, at + 2)).containsExactly("생성 문서 10", "생성 문서 60", "생성 문서 11");
        // 옮긴 문서에는 /order를 따로 보내지 않는다 — 자리는 move 한 번으로
        assertThat(wiki.moves).singleElement().satisfies(move -> {
            assertThat(move[0]).isEqualTo(w);
            assertThat(move[2]).isEqualTo(at);
        });
    }

    @Test
    void 대상이_지워져_새로_만든_문서는_이동_표시를_끈다() {
        // 77 #4 — 새로 만들면 이미 지금 부모 아래다. 표시가 남으면 형제 자리 계산에서 빠지고 결말도 경고가 된다
        MigrationJob job = full("REPORT");
        wiki.page(pageOf("생성 문서 65")).trashed = true;
        dc.movePage("1000065", "1000020");
        deltaRun(job);

        long recreated = pageOf("생성 문서 65");
        assertThat(wiki.page(recreated).parentId).isEqualTo(pageOf("생성 문서 20"));
        assertThat(wiki.moves).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_item WHERE job_id = ? AND move_pending",
                Long.class, job.getId())).isZero();
    }

    private long pageOf(String title) {
        return wiki.pages().stream().filter(p -> p.title.equals(title) && !p.trashed).findFirst().orElseThrow().id;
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
        // 부모 대기(DEFERRED)는 ready_at을 미룬다 — 시계를 흘려 다시 집히게 한다(옮긴 문서가 새 부모를 기다린다)
        java.util.concurrent.atomic.AtomicLong tick = new java.util.concurrent.atomic.AtomicLong();
        worker.drain(job.getId(), 10_000, () -> NOW.plusSeconds(60 * tick.incrementAndGet()));
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isIn(MigrationJobStatus.COMPLETED, MigrationJobStatus.COMPLETED_WITH_WARNINGS);
    }
}
