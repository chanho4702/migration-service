package com.platform.migrationservice.migration.confluence;

import com.platform.migrationservice.migration.MigrationJobService;
import com.platform.migrationservice.migration.confluence.dc.ConfluenceDcDiscoveryService;
import com.platform.migrationservice.migration.confluence.restriction.FakeMigrationPrincipalResolver;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.model.MigrationSpaceMapping;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationObjectMappingRepository;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.repository.MigrationSpaceMappingRepository;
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

/**
 * W3 — 위키 import 계약 E-2.5~E-2.8 반영: 문서 멱등 키, 이력 청크(historySlots + revisions:batch), 댓글 배치
 * (import key·답글 parentImportKey·DELETED 존중), 존재 확인 배치, 색인 보류 + 마감 재색인, 스페이스 생성.
 */
@SpringBootTest(properties = {
        "platform.migration.dc.history-versions=3",
        "platform.migration.dc.max-history-version-bytes=4096",
})
@ActiveProfiles("test")
class ConfluenceDcImportContractTest extends WikiImportTestSupport {

    private static final long ADMIN = 11L;
    private static final Instant NOW = Instant.parse("2026-11-23T09:00:00Z");

    @Autowired MigrationWorker worker;
    @Autowired JdbcTemplate jdbc;
    @Autowired MigrationJobService migrations;
    @Autowired ConfluenceDcDiscoveryService discovery;
    @Autowired MigrationJobRepository jobs;
    @Autowired MigrationSourceRepository sources;
    @Autowired MigrationObjectMappingRepository mappings;
    @Autowired MigrationSpaceMappingRepository spaceMappings;
    @Autowired FakePermissionClient permissions;
    @Autowired FakeMigrationPrincipalResolver principals;
    @Autowired WikiUploadClient uploads;

    private FakeConfluenceDcServer dc;
    private Long spaceId;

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
        dc.removePage("10002");
        dc.removePage("10003");
        dc.putPage("10001", "서비스 운영 가이드", null, "<p>현재본</p>", 4, List.of(), List.of(),
                FakeConfluenceDcServer.FakeRestrictions.none());
        dc.putHistory("10001", List.of(
                new FakeConfluenceDcServer.FakeVersion(1, "서비스 운영 가이드", "<p>v1</p>", "2026-01-01T00:00:00Z", "가", "변경"),
                new FakeConfluenceDcServer.FakeVersion(2, "서비스 운영 가이드", "<p>v2</p>", "2026-01-02T00:00:00Z", "나", "변경"),
                new FakeConfluenceDcServer.FakeVersion(3, "서비스 운영 가이드", "<p>v3</p>", "2026-01-03T00:00:00Z", "다", "변경")));
        dc.putComments("10001", List.of(
                FakeConfluenceDcServer.FakeComment.footer("c1", "<p>첫 댓글</p>", "홍길동", "2026-02-01T00:00:00Z"),
                FakeConfluenceDcServer.FakeComment.reply("c2", "c1", "<p>답글</p>", "김철수", "2026-02-02T00:00:00Z")));
    }

    @AfterEach
    void tearDown() {
        dc.stop();
    }

    @Test
    void 이력은_청크로_댓글은_배치로_가고_색인은_보류됐다가_마감에_한_번_다시_건다() {
        run();

        FakeWikiImportServer.FakePage page = wiki.pageTitled("서비스 운영 가이드");
        assertThat(page.importKey).isEqualTo("confluence-dc:127.0.0.1:10001");
        assertThat(page.historySlots).isEqualTo(3);
        assertThat(page.version).isEqualTo(4);
        assertThat(page.revisions).extracting(r -> r.version).containsExactly(1, 2, 3, 4);
        assertThat(wiki.revisionBatches.get()).isEqualTo(1);
        assertThat(wiki.commentBatches.get()).isEqualTo(1);
        List<FakeWikiImportServer.FakeComment> comments = wiki.commentsOf(page.id);
        assertThat(comments).hasSize(2);
        assertThat(comments.get(1).parentId()).isEqualTo(comments.get(0).id());
        // 색인 보류: 잡 동안의 위키 쓰기는 전부 보류 헤더를 달았고, 마감에 스페이스 재색인 한 번.
        assertThat(wiki.deferredWrites.get()).isPositive();
        assertThat(wiki.reindexRequests).containsExactly(spaceId);

        // 같은 원본을 다시 돌리면 존재 확인은 가벼운 배치 API로 한다(문서 조회로 첨부 전량을 받지 않는다).
        run();
        assertThat(wiki.existsCalls.get()).isPositive();
        assertThat(wiki.pages()).hasSize(1);
    }

    @Test
    void 응답을_잃은_재시도도_같은_문서를_돌려받고_사람이_지운_댓글은_되살리지_않는다() {
        run();
        FakeWikiImportServer.FakePage page = wiki.pageTitled("서비스 운영 가이드");
        wiki.removeComment(wiki.commentsOf(page.id).get(1).id());
        // 엔진 원장이 문서를 잃은 상황(응답 유실과 같다) — 다음 잡이 새로 만들려 해도 위키가 같은 키의 문서를 준다.
        mappings.deleteAll();
        dc.updatePage("10001", "서비스 운영 가이드", "<p>현재본</p>", 4);

        run();

        assertThat(wiki.pages()).filteredOn(p -> "서비스 운영 가이드".equals(p.title)).hasSize(1);
        assertThat(wiki.commentsOf(page.id)).hasSize(1);
    }

    @Test
    void 댓글_이력_조회가_속도_제한을_받으면_삼키지_않고_미뤘다가_빠짐없이_옮긴다() {
        dc.throttleOncePath = "/child/comment";
        MigrationJob job = job();
        discovery.discover(job.getId(), NOW);
        migrations.start(ADMIN, job.getId(), NOW);
        java.util.concurrent.atomic.AtomicLong tick = new java.util.concurrent.atomic.AtomicLong();
        worker.drain(job.getId(), 100, () -> NOW.plusSeconds(3600 * tick.incrementAndGet()));

        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
        assertThat(wiki.commentsOf(wiki.pageTitled("서비스 운영 가이드").id)).hasSize(2);
    }

    @Test
    void 이력은_위키_보관_개수_빼기_1까지만_옮기고_가장_오래된_판부터_뺀다() {
        wiki.revisionKeepCount = 3; // 현재본 1 + 이력 2

        run();

        FakeWikiImportServer.FakePage page = wiki.pageTitled("서비스 운영 가이드");
        assertThat(page.historySlots).isEqualTo(2);
        assertThat(page.revisions).anyMatch(r -> r.content != null && r.content.contains("v2"))
                .anyMatch(r -> r.content != null && r.content.contains("v3"))
                .noneMatch(r -> r.content != null && r.content.contains("v1"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_issue WHERE code = ?", Long.class,
                com.platform.migrationservice.migration.confluence.ImportedPageWriter.HISTORY_TRIMMED)).isEqualTo(1);
    }

    @Test
    void 새로_만들기_스페이스_매핑은_시작할_때_위키에_만든다() {
        MigrationJob job = job();
        spaceMappings.save(MigrationSpaceMapping.of(job.getId(), "OPS", null, "ops", "운영"));
        discovery.discover(job.getId(), NOW);

        migrations.start(ADMIN, job.getId(), NOW);

        Long created = spaceMappings.findByKeyJobIdOrderByKeySourceSpaceKeyAsc(job.getId()).get(0).getTargetSpaceId();
        assertThat(created).isNotNull();
        assertThat(created).isNotEqualTo(spaceId);
    }

    @Test
    void 대상_없이_새_스페이스만_만드는_잡도_만들고_끝까지_옮긴다() {
        permissions.allowAll(ADMIN); // 새로 만들기 매핑은 전역 관리자만
        var created = migrations.create(ADMIN, new com.platform.migrationservice.migration.dto.MigrationJobCreateRequest(
                MigrationProvider.CONFLUENCE_DC, "127.0.0.1", null, MigrationJobMode.IMPORT,
                new com.platform.migrationservice.migration.dto.MigrationSourceRequest(dc.baseUrl(), "ENG", "test-token"),
                null, null, List.of(new com.platform.migrationservice.migration.dto.MigrationSpaceMappingRequest("ENG", null,
                        new com.platform.migrationservice.migration.dto.MigrationSpaceMappingRequest.CreateSpace("ops", "운영"))),
                null));
        assertThat(created.targetSpaceId()).isNull();
        discovery.discover(created.id(), NOW);
        migrations.start(ADMIN, created.id(), NOW);
        worker.drain(created.id(), 100, () -> NOW);

        MigrationJob job = jobs.findById(created.id()).orElseThrow();
        assertThat(job.getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
        assertThat(job.getTargetSpaceId()).as("시작 때 만든 스페이스가 기본 대상").isNotNull().isNotEqualTo(spaceId);
        assertThat(wiki.pageTitled("서비스 운영 가이드").spaceId).isEqualTo(job.getTargetSpaceId());
    }

    @Test
    void 대상도_매핑도_없으면_잡을_만들_수_없다() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> migrations.create(ADMIN,
                        new com.platform.migrationservice.migration.dto.MigrationJobCreateRequest(
                                MigrationProvider.CONFLUENCE_DC, "127.0.0.1", null, MigrationJobMode.IMPORT,
                                new com.platform.migrationservice.migration.dto.MigrationSourceRequest(dc.baseUrl(), "ENG",
                                        "test-token"))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private void run() {
        MigrationJob job = job();
        discovery.discover(job.getId(), NOW);
        migrations.start(ADMIN, job.getId(), NOW);
        worker.drain(job.getId(), 100, () -> NOW);
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
    }

    private MigrationJob job() {
        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.CONFLUENCE_DC, "127.0.0.1", spaceId, ADMIN,
                MigrationJobMode.IMPORT));
        sources.save(MigrationSource.of(job.getId(), dc.baseUrl(), "ENG", "test-token"));
        return job;
    }
}
