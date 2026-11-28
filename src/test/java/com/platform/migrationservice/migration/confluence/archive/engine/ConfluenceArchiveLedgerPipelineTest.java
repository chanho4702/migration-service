package com.platform.migrationservice.migration.confluence.archive.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.MigrationJobService;
import com.platform.migrationservice.migration.confluence.FakeConfluenceDcServer;
import com.platform.migrationservice.migration.confluence.archive.SyntheticConfluenceArchive;
import com.platform.migrationservice.migration.confluence.restriction.FakeMigrationPrincipalResolver;
import com.platform.migrationservice.migration.discovery.MigrationDiscoveryRunner;
import com.platform.migrationservice.migration.model.MigrationItemStatus;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.model.MigrationObjectMapping;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.repository.MigrationItemRepository;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationObjectMappingRepository;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.repository.MigrationSpaceMappingRepository;
import com.platform.migrationservice.migration.model.MigrationSpaceMapping;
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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static com.platform.migrationservice.migration.confluence.archive.SyntheticConfluenceArchive.pageId;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * W4 AC-4.1(엔진 구간): 합성 컨플루언스 XML 아카이브(zip·풀린 디렉터리) → 발견 → EXTRACT → NORMALIZE → MEDIA_COPY →
 * RESOLVE → VERIFY → 가짜 위키 import 서버. 실제 원장(Testcontainers PostgreSQL)이고 목은 없다.
 *
 * 확인: 문서 수·계층·이력·댓글·형제 순서, 첨부는 blob 원장에 위치만(W2 전이라 PENDING → 잡은 RUNNING 유지),
 * 재실행 멱등, 그리고 **아카이브 1차 → 같은 sourceInstanceId의 DC REST 델타가 같은 문서를 갱신**(object map 공유).
 */
@SpringBootTest
@ActiveProfiles("test")
class ConfluenceArchiveLedgerPipelineTest extends WikiImportTestSupport {

    private static final long ADMIN = 11L;
    private static final Instant NOW = Instant.parse("2026-11-23T00:00:00Z");

    @Autowired JdbcTemplate jdbc;
    @Autowired MigrationDiscoveryRunner runner;
    @Autowired MigrationJobService migrations;
    @Autowired MigrationWorker worker;
    @Autowired MigrationJobRepository jobs;
    @Autowired MigrationItemRepository items;
    @Autowired MigrationSourceRepository sources;
    @Autowired MigrationObjectMappingRepository mappings;
    @Autowired FakePermissionClient permissions;
    @Autowired FakeMigrationPrincipalResolver principals;
    @Autowired ConfluenceArchiveSessions sessions;
    @Autowired MigrationSpaceMappingRepository spaceMappings;
    @Autowired com.platform.migrationservice.migration.MigrationBlobRetryService blobRetry;
    @Value("${platform.migration.source-dir}") String sourceDir;

    private final ObjectMapper json = new ObjectMapper();
    private Long spaceId;
    private Path dir;

    @BeforeEach
    void setUp() throws Exception {
        wiki.reset();
        permissions.reset();
        principals.reset();
        TestLedger.reset(jdbc);
        spaceId = wiki.putSpace("아카이브 이관 대상");
        permissions.allow(ADMIN, spaceId, SpaceAction.ADMIN);
        dir = Files.createDirectories(Path.of(sourceDir).resolve("confluence-" + UUID.randomUUID()));
    }

    @AfterEach
    void tearDown() {
        sessions.closeAll();
    }

    private static SyntheticConfluenceArchive.Options options() {
        SyntheticConfluenceArchive.Options o = new SyntheticConfluenceArchive.Options();
        o.pages = 9;
        o.fanout = 3;
        o.historyVersions = 2;
        o.commentEvery = 4;
        return o;
    }

    @Test
    void zip_아카이브를_첨부까지_위키에_확정하고_COMPLETED로_끝나며_재실행해도_늘지_않는다() throws Exception {
        SyntheticConfluenceArchive.Options o = options();
        SyntheticConfluenceArchive.write(dir.resolve("space.zip"), o);
        MigrationJob job = archiveJob("wiki.example.com", relative(dir.resolve("space.zip")));

        MigrationDiscoveryRunner.Tally tally = runner.runNow(job.getId(), NOW);
        assertThat(tally.discovered()).isEqualTo(o.pages);
        migrations.start(ADMIN, job.getId(), NOW);
        worker.drain(job.getId(), 500, () -> NOW);

        assertThat(jdbc.queryForList("SELECT external_object_id || ':' || status || ':' || stage || ':' "
                + "|| coalesce(last_error_code, '-') FROM migration_item WHERE job_id = ? AND status <> 'COMPLETED'",
                String.class, job.getId())).isEmpty();
        assertThat(wiki.pageCount()).isEqualTo(o.pages);

        // 계층: 원본 부모의 대상 문서가 위키 부모 — object map은 DC 이름공간
        for (int i = 0; i < o.pages; i++) {
            FakeWikiImportServer.FakePage page = wiki.page(target("wiki.example.com", pageId(i)));
            assertThat(page.title).isEqualTo("Page " + i);
            assertThat(page.content).contains("Page " + i);
            if (i == 0) {
                assertThat(page.parentId).isNull();
            } else {
                assertThat(page.parentId).as("page " + i)
                        .isEqualTo(target("wiki.example.com", pageId((i - 1) / o.fanout)));
            }
            // 지난 버전 2 + 현재본
            assertThat(page.revisions).as("revisions of " + i).hasSize(3);
        }
        // 댓글: 0·4·8번 문서에 최상위 + 답글
        assertThat(wiki.commentsOf(target("wiki.example.com", pageId(4)))).hasSize(2);
        assertThat(wiki.commentsOf(target("wiki.example.com", pageId(1)))).isEmpty();

        // 첨부: 통합 포트(CONFLUENCE_ARCHIVE opener)로 위키에 확정 — 크기·sha256이 원본 바이트와 같다
        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_blob WHERE job_id = ? AND status = 'COMPLETED'",
                Integer.class, job.getId())).isEqualTo(o.pages);
        String locator = jdbc.queryForObject("SELECT source_locator FROM migration_blob WHERE job_id = ? ORDER BY id LIMIT 1",
                String.class, job.getId());
        assertThat(json.readTree(locator).path("kind").asText()).isEqualTo(ConfluenceArchiveBlobSourceOpener.KIND);
        assertThat(ConfluenceArchiveBlobLedger.refOf(locator).version()).isEqualTo(2);
        for (int i = 0; i < o.pages; i++) {
            FakeWikiImportServer.FakePage page = wiki.page(target("wiki.example.com", pageId(i)));
            byte[] bytes = SyntheticConfluenceArchive.attachmentBytes(i, 2, o.attachmentBytes);
            var file = page.attachment("file-" + i + ".bin").orElseThrow(() -> new AssertionError("첨부 없음"));
            assertThat(file.size).isEqualTo(bytes.length);
            assertThat(file.checksum).isEqualTo(sha256(bytes));
        }
        // 첨부까지 끝났으니 잡이 마감된다(blob PENDING이 남으면 원장이 닫지 않는다)
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isIn(MigrationJobStatus.COMPLETED,
                MigrationJobStatus.COMPLETED_WITH_WARNINGS);

        // 재실행(새 잡, 같은 원본) — 문서·리비전이 늘지 않는다
        MigrationJob again = archiveJob("wiki.example.com", relative(dir.resolve("space.zip")));
        runner.runNow(again.getId(), NOW);
        migrations.start(ADMIN, again.getId(), NOW);
        worker.drain(again.getId(), 500, () -> NOW);
        assertThat(wiki.pageCount()).isEqualTo(o.pages);
        assertThat(wiki.pages()).allSatisfy(page -> assertThat(page.revisions).hasSize(3));
        // 같은 첨부를 다시 쌓지 않는다
        assertThat(wiki.pages()).allSatisfy(page -> assertThat(page.attachments).hasSize(1));
    }

    @Test
    void 풀린_디렉터리_아카이브도_같은_결과이고_발견은_중단점부터_잇는다() throws Exception {
        SyntheticConfluenceArchive.Options o = options();
        Path zip = dir.resolve("src.zip");
        SyntheticConfluenceArchive.write(zip, o);
        Path unpacked = Files.createDirectories(dir.resolve("unpacked"));
        try (ZipFile zf = new ZipFile(zip.toFile())) {
            for (ZipEntry e : Collections.list(zf.entries())) {
                Path t = unpacked.resolve(e.getName());
                Files.createDirectories(t.getParent());
                try (InputStream in = zf.getInputStream(e)) {
                    Files.copy(in, t);
                }
            }
        }
        MigrationJob job = archiveJob("dir.example.com", relative(unpacked));
        // 중단 흉내: 앞 3개까지 흘리고 실패한 발견(체크포인트 남음) → 다시 누르면 그 다음 id부터 잇는다
        jdbc.update("UPDATE migration_job SET discovery_state = 'FAILED' WHERE id = ?", job.getId());
        jdbc.update("INSERT INTO migration_discovery_checkpoint (job_id, cursor_key, cursor, done) VALUES (?, 'pages', ?, false)",
                job.getId(), Long.toString(pageId(2)));
        MigrationDiscoveryRunner.Tally resumed = runner.runNow(job.getId(), NOW);
        assertThat(resumed.discovered()).isEqualTo(o.pages - 3);
        assertThat(items.findAll().stream().map(i -> i.getExternalObjectId()).toList())
                .doesNotContain(Long.toString(pageId(0)), Long.toString(pageId(2)))
                .contains(Long.toString(pageId(3)), Long.toString(pageId(8)));

        // 같은 디렉터리 원본을 새 잡으로 처음부터 — 끝까지 옮겨진다
        MigrationJob full = archiveJob("dir.example.com", relative(unpacked));
        assertThat(runner.runNow(full.getId(), NOW).discovered()).isEqualTo(o.pages);
        migrations.start(ADMIN, full.getId(), NOW);
        worker.drain(full.getId(), 500, () -> NOW);
        assertThat(items.findByJobIdAndStatusOrderByIdAsc(full.getId(), MigrationItemStatus.DEAD_LETTER)).isEmpty();
        assertThat(wiki.pageCount()).isEqualTo(o.pages);
        assertThat(wiki.page(target("dir.example.com", pageId(7))).parentId)
                .isEqualTo(target("dir.example.com", pageId(2)));
    }

    @Test
    void 아카이브_1차_뒤_같은_인스턴스의_DC_델타가_같은_문서를_갱신한다() throws Exception {
        SyntheticConfluenceArchive.Options o = options();
        o.historyVersions = 0;
        o.commentEvery = 0;
        o.attachments = false;
        SyntheticConfluenceArchive.write(dir.resolve("space.zip"), o);

        FakeConfluenceDcServer dc = new FakeConfluenceDcServer();
        try {
            String instance = "127.0.0.1"; // DC 잡의 기본 sourceInstanceId(= baseUrl 호스트)와 같게
            MigrationJob archive = archiveJob(instance, relative(dir.resolve("space.zip")));
            runner.runNow(archive.getId(), NOW);
            migrations.start(ADMIN, archive.getId(), NOW);
            worker.drain(archive.getId(), 500, () -> NOW);
            assertThat(jobs.findById(archive.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
            assertThat(wiki.pageCount()).isEqualTo(o.pages);
            long changedTarget = target(instance, pageId(4));
            long untouchedTarget = target(instance, pageId(5));
            int untouchedRevisions = wiki.page(untouchedTarget).revisions.size();

            // 원본 DC: 같은 문서들, 4번만 버전이 오르고 제목·본문이 바뀌었다
            dc.seedGenerated(0);
            for (int i = 0; i < o.pages; i++) {
                String parent = i == 0 ? null : Long.toString(pageId((i - 1) / o.fanout));
                boolean changed = i == 4;
                dc.putPage(Long.toString(pageId(i)), changed ? "Page 4 (수정)" : "Page " + i, parent,
                        changed ? "<p>DC에서 고친 본문</p>" : SyntheticConfluenceArchive.pageBody(i),
                        changed ? 2 : 1, List.of(), List.of(), FakeConfluenceDcServer.FakeRestrictions.none());
            }
            MigrationJob delta = jobs.save(MigrationJob.create(MigrationProvider.CONFLUENCE_DC, instance, spaceId,
                    ADMIN, MigrationJobMode.IMPORT));
            sources.save(MigrationSource.of(delta.getId(), dc.baseUrl(), "ENG", "test-token"));
            runner.runNow(delta.getId(), NOW);
            migrations.start(ADMIN, delta.getId(), NOW);
            worker.drain(delta.getId(), 500, () -> NOW);

            assertThat(jdbc.queryForList("SELECT external_object_id || ':' || status || ':' || coalesce(last_error_code,'-') "
                    + "FROM migration_item WHERE job_id = ? AND status <> 'COMPLETED'", String.class, delta.getId())).isEmpty();
            assertThat(wiki.pageCount()).as("DC 델타가 새 문서를 만들지 않는다").isEqualTo(o.pages);
            assertThat(wiki.page(changedTarget).title).isEqualTo("Page 4 (수정)");
            assertThat(wiki.page(changedTarget).content).contains("DC에서 고친 본문");
            assertThat(target(instance, pageId(4))).isEqualTo(changedTarget);
            assertThat(wiki.page(untouchedTarget).revisions).hasSize(untouchedRevisions);
        } finally {
            dc.stop();
        }
    }

    @Test
    void 사이트_내보내기는_스페이스_매핑대로_대상_스페이스에_나눠_넣는다() throws Exception {
        SyntheticConfluenceArchive.Options o = options();
        o.site = true;
        o.pages = 10;
        o.secondSpaceFrom = 6; // 0~5 = ENG 트리, 6~9 = OPS 트리
        o.commentEvery = 0;
        SyntheticConfluenceArchive.write(dir.resolve("site.zip"), o);
        long opsSpace = wiki.putSpace("운영 대상");
        permissions.allow(ADMIN, opsSpace, SpaceAction.ADMIN);

        MigrationJob job = archiveJob("site.example.com", relative(dir.resolve("site.zip")));
        spaceMappings.save(MigrationSpaceMapping.of(job.getId(), "ENG", spaceId, null, null));
        spaceMappings.save(MigrationSpaceMapping.of(job.getId(), "OPS", opsSpace, null, null));
        assertThat(runner.runNow(job.getId(), NOW).discovered()).isEqualTo(10);
        migrations.start(ADMIN, job.getId(), NOW);
        worker.drain(job.getId(), 500, () -> NOW);

        assertThat(items.findByJobIdAndStatusOrderByIdAsc(job.getId(), MigrationItemStatus.DEAD_LETTER)).isEmpty();
        for (int i = 0; i < o.pages; i++) {
            FakeWikiImportServer.FakePage page = wiki.page(target("site.example.com", pageId(i)));
            long expectedSpace = i >= o.secondSpaceFrom ? opsSpace : spaceId;
            assertThat(page.spaceId).as("space of page " + i).isEqualTo(expectedSpace);
            Long parent = SyntheticConfluenceArchive.parentOf(o, i);
            if (parent == null) {
                assertThat(page.parentId).as("root " + i).isNull();
            } else {
                assertThat(page.parentId).as("parent of " + i).isEqualTo(target("site.example.com", parent));
            }
        }
    }

    @Test
    void 매핑에_없는_스페이스는_발견하지_않고_새로_만들기_매핑은_위키에_스페이스를_만들어_넣는다() throws Exception {
        SyntheticConfluenceArchive.Options o = options();
        o.site = true;
        o.pages = 8;
        o.secondSpaceFrom = 5;
        o.commentEvery = 0;
        SyntheticConfluenceArchive.write(dir.resolve("site.zip"), o);

        // ENG만 매핑 — OPS 문서는 발견하지 않는다(INFO 이슈)
        MigrationJob onlyEng = archiveJob("only-eng.example.com", relative(dir.resolve("site.zip")));
        spaceMappings.save(MigrationSpaceMapping.of(onlyEng.getId(), "ENG", spaceId, null, null));
        assertThat(runner.runNow(onlyEng.getId(), NOW).discovered()).isEqualTo(5);
        assertThat(issueCodes(onlyEng.getId())).contains(ConfluenceArchiveIssues.SPACE_NOT_MAPPED);

        // 새로 만들기 매핑 — 위키 POST /spaces(키 멱등)로 만든 스페이스에 OPS 트리가 들어간다
        MigrationJob create = archiveJob("create.example.com", relative(dir.resolve("site.zip")));
        spaceMappings.save(MigrationSpaceMapping.of(create.getId(), "ENG", spaceId, null, null));
        spaceMappings.save(MigrationSpaceMapping.of(create.getId(), "OPS", null, "ops", "운영"));
        runner.runNow(create.getId(), NOW);
        migrations.start(ADMIN, create.getId(), NOW);
        worker.drain(create.getId(), 500, () -> NOW);
        assertThat(items.findByJobIdAndStatusOrderByIdAsc(create.getId(), MigrationItemStatus.DEAD_LETTER)).isEmpty();
        Long created = jdbc.queryForObject("SELECT target_space_id FROM migration_space_mapping "
                + "WHERE job_id = ? AND source_space_key = 'OPS'", Long.class, create.getId());
        assertThat(created).isNotNull().isNotEqualTo(spaceId);
        for (int i = 0; i < o.pages; i++) {
            long expected = i >= o.secondSpaceFrom ? created : spaceId;
            assertThat(wiki.page(target("create.example.com", pageId(i))).spaceId).as("page " + i).isEqualTo(expected);
        }
    }

    private static String sha256(byte[] bytes) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @Test
    void 엔트리가_빠진_첨부는_그것만_데드레터고_원본을_고친_뒤_첨부_재시도는_문서를_다시_쓰지_않는다() throws Exception {
        SyntheticConfluenceArchive.Options o = options();
        o.pages = 4;
        o.commentEvery = 0;
        o.missingAttachmentAt = 2;
        Path zip = dir.resolve("space.zip");
        SyntheticConfluenceArchive.write(zip, o);
        MigrationJob job = archiveJob("retry.example.com", relative(zip));
        runner.runNow(job.getId(), NOW);
        migrations.start(ADMIN, job.getId(), NOW);
        worker.drain(job.getId(), 500, () -> NOW);

        // 문서는 전부 옮겨지고, 엔트리가 없는 첨부 하나만 데드레터(그 이유 코드로)
        assertThat(items.findByJobIdAndStatusOrderByIdAsc(job.getId(), MigrationItemStatus.DEAD_LETTER)).isEmpty();
        assertThat(jdbc.queryForList("SELECT status || ':' || coalesce(last_error_code,'-') FROM migration_blob "
                + "WHERE job_id = ? AND status <> 'COMPLETED'", String.class, job.getId()))
                .containsExactly("DEAD_LETTER:" + com.platform.migrationservice.migration.confluence.archive.ArchiveCodes.ATTACHMENT_ENTRY_MISSING);
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED_WITH_WARNINGS);
        long page2 = target("retry.example.com", pageId(2));
        int revisions = wiki.page(page2).revisions.size();
        assertThat(wiki.page(page2).attachment("file-2.bin")).isEmpty();

        // 운영자가 빠진 엔트리를 채운 백업으로 갈아 끼운다(같은 경로) → 첨부만 재시도
        o.missingAttachmentAt = -1;
        sessions.closeAll();
        SyntheticConfluenceArchive.write(zip, o);
        blobRetry.retry(ADMIN, job.getId(), new com.platform.migrationservice.migration.dto.MigrationBlobRetryRequest(
                null, null, com.platform.migrationservice.migration.confluence.archive.ArchiveCodes.ATTACHMENT_ENTRY_MISSING));
        worker.drain(job.getId(), 500, () -> NOW);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_blob WHERE job_id = ? AND status <> 'COMPLETED'",
                Integer.class, job.getId())).isZero();
        var file = wiki.page(page2).attachment("file-2.bin").orElseThrow(() -> new AssertionError("재시도 후에도 첨부 없음"));
        assertThat(file.checksum).isEqualTo(sha256(SyntheticConfluenceArchive.attachmentBytes(2, 2, o.attachmentBytes)));
        // 문서는 다시 쓰지 않는다(새 리비전 없음) — 첨부만 붙는다
        assertThat(wiki.page(page2).revisions).hasSize(revisions);
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
    }

    @Test
    void 델타_실행이_시작되면_모든_노드의_열린_세션이_다음_대여에서_새_원본으로_다시_열린다() throws Exception {
        SyntheticConfluenceArchive.Options o = options();
        o.pages = 2;
        o.commentEvery = 0;
        Path zip = dir.resolve("space.zip");
        SyntheticConfluenceArchive.write(zip, o);
        MigrationJob job = archiveJob("gen.example.com", relative(zip));
        MigrationSource source = sources.findById(job.getId()).orElseThrow();
        String before;
        try (ConfluenceArchiveSessions.Lease lease = sessions.lease(job.getId(), source)) {
            before = lease.fingerprint();
        }
        // 같은 경로에 다른 백업 — 세대가 그대로면 캐시된 세션을 그대로 쓴다(원본을 다시 재지 않는다)
        Files.move(zip, dir.resolve("old.zip"));
        o.attachmentBytes = 99;
        SyntheticConfluenceArchive.write(zip, o);
        try (ConfluenceArchiveSessions.Lease lease = sessions.lease(job.getId(), source)) {
            assertThat(lease.fingerprint()).isEqualTo(before);
        }
        // 델타 시작(실행 행 추가) → 다음 대여가 지문을 다시 재서 새 원본으로 연다
        jdbc.update("INSERT INTO migration_run (job_id, type, status, started_at) VALUES (?, 'DELTA', 'RUNNING', now())",
                job.getId());
        try (ConfluenceArchiveSessions.Lease lease = sessions.lease(job.getId(), source)) {
            assertThat(lease.fingerprint()).isNotEqualTo(before).isEqualTo(sessions.fingerprint(source));
            var bundle = lease.reader().assemble(Long.toString(pageId(1)), 0, false);
            assertThat(bundle.attachments().get(0).fileSize()).isEqualTo(99);
        }
    }

    private long target(String instance, long sourcePageId) {
        return mappings.findBySourceKey(MigrationObjectMapping.sourceKeyFor(MigrationProvider.CONFLUENCE_DC, instance,
                        Long.toString(sourcePageId)))
                .map(MigrationObjectMapping::getTargetPageId)
                .orElseThrow(() -> new AssertionError("object map 없음: " + sourcePageId));
    }

    private List<String> issueCodes(long jobId) {
        return jdbc.queryForList("SELECT DISTINCT code FROM migration_issue WHERE job_id = ?", String.class, jobId);
    }

    private String relative(Path path) {
        return Path.of(sourceDir).relativize(path).toString().replace('\\', '/');
    }

    private MigrationJob archiveJob(String instance, String relativePath) {
        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.CONFLUENCE_ARCHIVE, instance, spaceId, ADMIN,
                MigrationJobMode.IMPORT));
        ObjectNode config = json.createObjectNode();
        config.putObject("location").put("kind", "MOUNT").put("path", relativePath);
        sources.save(MigrationSource.ofConfig(job.getId(), config.toString(), null));
        return job;
    }
}
