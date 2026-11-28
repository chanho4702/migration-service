package com.platform.migrationservice.migration.notion.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.MigrationJobService;
import com.platform.migrationservice.migration.discovery.MigrationDiscoveryRunner;
import com.platform.migrationservice.migration.model.MigrationItemStatus;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.model.MigrationObjectMapping;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.notion.api.FakeNotionServer;
import com.platform.migrationservice.migration.notion.export.SyntheticNotionExport;
import com.platform.migrationservice.migration.repository.MigrationItemRepository;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationObjectMappingRepository;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.worker.MigrationWorker;
import com.platform.migrationservice.permission.FakePermissionClient;
import com.platform.migrationservice.permission.SpaceAction;
import com.platform.migrationservice.support.TestLedger;
import com.platform.migrationservice.wiki.WikiImportTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 노션 두 공급자를 실제 원장(Testcontainers PostgreSQL)에 연결해 발견 → EXTRACT → NORMALIZE → MEDIA_COPY →
 * RESOLVE → VERIFY를 끝까지 돈다. 원본은 합성 내보내기 zip(마운트 디렉터리)과 가짜 노션 HTTP 서버, 대상은
 * 가짜 위키 import 서버 — 셋 다 실제 I/O다(목 금지).
 *
 * 확인하는 사실: 계층(부모 문서), 재실행 멱등(문서 수 그대로), blob 원장 등록(위치만, 바이트는 W2), 그리고
 * AC-8.2 — 내보내기와 API가 같은 워크스페이스 id로 object map을 공유해 중복 문서가 생기지 않는다.
 */
@SpringBootTest
@ActiveProfiles("test")
class NotionLedgerPipelineTest extends WikiImportTestSupport {

    private static final long ADMIN = 11L;
    private static final Instant NOW = Instant.parse("2026-11-23T00:00:00Z");
    private static final FakeNotionServer NOTION = start();
    private static final byte[] IMAGE = {(byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3, 4};

    private static FakeNotionServer start() {
        try {
            return new FakeNotionServer();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    @DynamicPropertySource
    static void notionProperties(DynamicPropertyRegistry registry) {
        registry.add("platform.migration.notion.base-url", NOTION::baseUrl);
        // 가짜 서버의 서명 URL은 http://127.0.0.1 — 테스트에서만 허용 호스트에 더한다
        registry.add("platform.migration.notion.extra-file-hosts", () -> "127.0.0.1");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired MigrationDiscoveryRunner runner;
    @Autowired MigrationJobService migrations;
    @Autowired MigrationWorker worker;
    @Autowired MigrationJobRepository jobs;
    @Autowired MigrationItemRepository items;
    @Autowired MigrationSourceRepository sources;
    @Autowired MigrationObjectMappingRepository mappings;
    @Autowired FakePermissionClient permissions;
    @Autowired NotionExportSessions sessions;
    @Autowired NotionApiDiscoverySource apiDiscovery;
    @Autowired NotionApiExtractHandler apiExtract;
    @Autowired com.platform.migrationservice.migration.delta.MigrationDeltaService delta;
    @Autowired com.platform.migrationservice.migration.MigrationBlobRetryService blobRetry;
    @Autowired com.platform.migrationservice.migration.MigrationItemIntake intake;
    @Value("${platform.migration.source-dir}") String sourceDir;

    private final ObjectMapper json = new ObjectMapper();
    private Long spaceId;
    private Path exportDir;

    @BeforeEach
    void setUp() throws IOException {
        wiki.reset();
        permissions.reset();
        TestLedger.reset(jdbc);
        NOTION.resetRateWindow();
        spaceId = wiki.putSpace("노션 이관 대상");
        permissions.allow(ADMIN, spaceId, SpaceAction.ADMIN);
        exportDir = Path.of(sourceDir).resolve("notion-" + UUID.randomUUID());
        Files.createDirectories(exportDir);
    }

    @AfterEach
    void tearDown() {
        sessions.closeAll();
    }

    @Test
    void 내보내기_잡이_계층_DB_첨부원장까지_옮기고_재실행해도_문서가_늘지_않는다() throws Exception {
        SyntheticNotionExport.Expected expected = SyntheticNotionExport.seed(5).pages(12).fanout(3)
                .databases(1).rowsPerDatabase(3).attachmentsPerPage(1).parts(2).write(exportDir);

        MigrationJob job = exportJob("workspace-export");
        MigrationDiscoveryRunner.Tally tally = runner.runNow(job.getId(), NOW);
        assertThat(tally.discovered()).isEqualTo(expected.pageCount());

        migrations.start(ADMIN, job.getId(), NOW);
        drain(job.getId());

        assertThat(jdbc.queryForList("SELECT status || ':' || stage || ':' || coalesce(last_error_code, '-') "
                + "FROM migration_item WHERE job_id = ? AND status <> 'COMPLETED'", String.class, job.getId())).isEmpty();
        // 첨부까지 W2 경로로 위키에 확정돼 잡이 마감된다
        assertThat(jdbc.queryForList("SELECT status || ':' || coalesce(last_error_code, '-') FROM migration_blob "
                + "WHERE job_id = ? AND status <> 'COMPLETED'", String.class, job.getId())).isEmpty();
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus())
                .isIn(MigrationJobStatus.COMPLETED, MigrationJobStatus.COMPLETED_WITH_WARNINGS);
        assertThat(items.findByJobIdAndStatusOrderByIdAsc(job.getId(), MigrationItemStatus.DEAD_LETTER)).isEmpty();
        assertThat(wiki.pageCount()).isEqualTo((int) expected.pageCount());

        // 계층: 원본 부모의 대상 문서가 곧 위키 부모다. object map은 NOTION 이름공간(AC-8.2)
        for (Map.Entry<String, String[]> page : expected.pages().entrySet()) {
            long target = targetOf("workspace-export", page.getValue()[0]);
            Long parent = wiki.page(target).parentId;
            if (page.getValue()[1] == null) {
                assertThat(parent).as(page.getKey()).isNull();
            } else {
                assertThat(parent).as(page.getKey()).isEqualTo(targetOf("workspace-export", page.getValue()[1]));
            }
        }
        String bodies = String.join("\n", wiki.pages().stream().map(page -> page.content).toList());
        assertThat(bodies).contains(":::details[접힌 내용]").contains("::::columns")
                .contains(":::properties").contains("| 이름 | 상태 |");
        // 문서 사이 링크: 게시 전에 옮긴 문서로, 나머지는 잡 마무리 링크 정리가 위키 주소로 바꿨다 — 임시 링크가 남지 않는다
        assertThat(bodies).doesNotContain("notion-page:").contains("](/wiki/spaces/" + spaceId + "/pages/");
        // 첨부: 원장에는 zip 좌표, 위키에는 바이트(sha256 대조), 본문 참조는 위키가 준 주소로 바뀌었다
        Integer blobs = jdbc.queryForObject("SELECT count(*) FROM migration_blob WHERE job_id = ?", Integer.class,
                job.getId());
        assertThat(blobs).isEqualTo((int) expected.assetCount());
        String locator = jdbc.queryForObject("SELECT source_locator FROM migration_blob WHERE job_id = ? LIMIT 1",
                String.class, job.getId());
        assertThat(json.readTree(locator).path("locator").asText()).startsWith("notion-export:p=");
        List<String> uploaded = wiki.pages().stream().flatMap(page -> page.attachments.stream())
                .map(attachment -> attachment.checksum).toList();
        assertThat(uploaded).containsExactlyInAnyOrderElementsOf(expected.assets().values());
        assertThat(bodies).doesNotContain("](attachment:");
        assertThat(bodies).contains("file-0.bin](");
        assertThat(issueCodes(job.getId())).doesNotContain("NOTION_MEDIA_NOT_COPIED");

        // 재실행 — 원본이 그대로면 새 문서·새 리비전이 없다(첫 실행의 링크 정리 리비전까지가 전부)
        Map<Long, Integer> revisions = new java.util.HashMap<>();
        wiki.pages().forEach(page -> revisions.put(page.id, page.revisions.size()));
        assertThat(revisions.values()).allSatisfy(count -> assertThat(count).isBetween(1, 2));
        MigrationJob again = exportJob("workspace-export");
        runner.runNow(again.getId(), NOW);
        migrations.start(ADMIN, again.getId(), NOW);
        drain(again.getId());
        assertThat(wiki.pageCount()).isEqualTo((int) expected.pageCount());
        assertThat(wiki.pages()).allSatisfy(page -> assertThat(page.revisions).hasSize(revisions.get(page.id)));
        // 다시 받지도 올리지도 않는다 — 이번 잡의 blob은 원본 그대로라 건너뛰고 잡은 마감된다
        assertThat(wiki.pages().stream().mapToLong(page -> page.attachments.size()).sum())
                .isEqualTo(expected.assetCount());
        assertThat(jobs.findById(again.getId()).orElseThrow().getStatus())
                .isIn(MigrationJobStatus.COMPLETED, MigrationJobStatus.COMPLETED_WITH_WARNINGS);
    }

    @Test
    void API_잡이_하위_페이지와_데이터베이스_행까지_옮기고_내보내기와_object_map을_공유한다() throws Exception {
        Ids ids = seedNotion();

        MigrationJob job = apiJob("workspace-shared", ids.root());
        MigrationDiscoveryRunner.Tally tally = runner.runNow(job.getId(), NOW);
        assertThat(tally.discovered()).isEqualTo(5);

        migrations.start(ADMIN, job.getId(), NOW);
        drain(job.getId());

        assertThat(items.findByJobIdAndStatusOrderByIdAsc(job.getId(), MigrationItemStatus.DEAD_LETTER)).isEmpty();
        assertThat(wiki.pageCount()).as(jdbc.queryForList("SELECT external_object_id || ':' || status || ':' || stage "
                + "|| ':' || coalesce(last_error_code, '-') FROM migration_item WHERE job_id = ? ORDER BY id",
                String.class, job.getId()).toString()).isEqualTo(5);
        long root = targetOf("workspace-shared", ids.root());
        long child = targetOf("workspace-shared", ids.child());
        long database = targetOf("workspace-shared", ids.database());
        assertThat(wiki.page(child).parentId).isEqualTo(root);
        assertThat(wiki.page(database).parentId).isEqualTo(root);
        assertThat(wiki.page(targetOf("workspace-shared", ids.row())).parentId).isEqualTo(database);
        // 노션 페이지 링크는 옮겨진 대상 문서 주소로(Codex 65 P1)
        assertThat(wiki.page(root).content).contains("[하위 문서](/wiki/spaces/" + spaceId + "/pages/" + child + ")")
                .doesNotContain("notion-page:");
        assertThat(wiki.page(database).content).contains("| 이름 | 상태 |")
                .contains("[첫 행](/wiki/spaces/" + spaceId + "/pages/" + targetOf("workspace-shared", ids.row()) + ")")
                .contains(":status[완료]{.success}");
        assertThat(wiki.page(targetOf("workspace-shared", ids.row())).content).startsWith(":::properties");
        // 파일은 URL이 아니라 위치로 원장에 — 전송 직전에 블록을 다시 조회해 받은 서명 URL로 내려받았다
        String locator = jdbc.queryForObject("SELECT source_locator FROM migration_blob WHERE job_id = ?",
                String.class, job.getId());
        assertThat(json.readTree(locator).path("locator").asText())
                .isEqualTo("notion-file:block=" + ids.image() + ";page=" + ids.root());
        assertThat(locator).doesNotContain("X-Amz").doesNotContain("http");
        assertThat(wiki.page(root).attachments).singleElement()
                .satisfies(attachment -> assertThat(attachment.checksum).isEqualTo(SyntheticNotionExport.sha256(IMAGE)));
        assertThat(wiki.page(root).content).contains("![](").doesNotContain("](attachment:")
                .doesNotContain("이관되지 않은");
        assertThat(NOTION.requests()).contains("GET /v1/blocks/" + ids.image());
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus())
                .isIn(MigrationJobStatus.COMPLETED, MigrationJobStatus.COMPLETED_WITH_WARNINGS);
        assertThat(NOTION.rateLimitedCount()).isZero();

        // AC-8.2 — 같은 워크스페이스 id로 내보내기를 돌리면 같은 문서를 갱신한다(중복 0)
        String compact = ids.child().replace("-", "");
        SyntheticNotionExport.zip(exportDir.resolve("Export-Part-1.zip"), zip -> put(zip,
                "하위 문서 " + compact + ".html",
                "<html><head><title>하위 문서 v2</title></head><body><article id=\"" + ids.child()
                        + "\" class=\"page sans\"><header><h1 class=\"page-title\">하위 문서 v2</h1></header>"
                        + "<div class=\"page-body\"><p class=\"\">내보내기에서 온 본문</p></div></article></body></html>"));
        MigrationJob export = exportJob("workspace-shared");
        runner.runNow(export.getId(), NOW);
        migrations.start(ADMIN, export.getId(), NOW);
        drain(export.getId());

        assertThat(wiki.pageCount()).isEqualTo(5);
        assertThat(targetOf("workspace-shared", ids.child())).isEqualTo(child);
        assertThat(wiki.page(child).title).isEqualTo("하위 문서 v2");
        assertThat(wiki.page(child).content).contains("내보내기에서 온 본문");
    }

    @Test
    void API_발견은_원본_요청마다_lease를_확인해_끊기고_크기가_일정한_커서에서_잇는다() {
        // Codex 65 P1(lease) + 64 #11(frontier) — 큐 JSON 대신 원장이 frontier, 커서는 {after, partial}뿐이다
        Ids ids = seedNotion();
        MigrationJob job = apiJob("workspace-lease", ids.root());
        Map<String, String> checkpoints = new java.util.concurrent.ConcurrentHashMap<>();
        java.util.Set<String> done = java.util.concurrent.ConcurrentHashMap.newKeySet();
        int[] budget = {3};
        List<String> cursors = new java.util.ArrayList<>();
        com.platform.migrationservice.migration.discovery.DiscoveryContext context =
                new com.platform.migrationservice.migration.discovery.DiscoveryContext() {
                    public long jobId() { return job.getId(); }
                    public Instant now() { return NOW; }
                    public MigrationSource source() { return sources.findById(job.getId()).orElseThrow(); }
                    public java.util.Optional<String> cursor(String key) { return java.util.Optional.ofNullable(checkpoints.get(key)); }
                    public boolean isDone(String key) { return done.contains(key); }
                    public int accept(String key, String next, List<com.platform.migrationservice.migration.discovery.DiscoveredItem> batch) {
                        checkpoints.put(key, next);
                        cursors.add(next);
                        return intake.upsertBatch(job.getId(), batch);
                    }
                    public int acceptBlobs(List<com.platform.migrationservice.migration.discovery.DiscoveredBlob> blobs) { return 0; }
                    public void markDone(String key, String last) { checkpoints.put(key, last); done.add(key); }
                    public void recordSourceName(String name) { }
                    public boolean keepGoing() { return budget[0]-- > 0; }
                };

        apiDiscovery.discover(context);
        long partial = jdbc.queryForObject("SELECT count(*) FROM migration_item WHERE job_id = ?", Long.class,
                job.getId());
        assertThat(partial).isLessThan(5);
        assertThat(done).doesNotContain(NotionApiDiscoverySource.EXPAND);

        budget[0] = Integer.MAX_VALUE;
        apiDiscovery.discover(context);
        assertThat(jdbc.queryForList("SELECT external_object_id FROM migration_item WHERE job_id = ?", String.class,
                job.getId())).containsExactlyInAnyOrder(ids.root(), ids.child(), ids.database(), ids.row(), ids.row2());
        assertThat(done).contains(NotionApiDiscoverySource.ROOTS, NotionApiDiscoverySource.EXPAND);
        assertThat(cursors).allSatisfy(cursor -> assertThat(cursor.length()).isLessThan(200));
    }

    @Test
    void 데드레터_첨부를_되살리면_문서는_다시_쓰지_않고_그_첨부만_올려_본문_참조를_고친다() throws Exception {
        // BE1 blobs/retry 계약 — 원본이 그대로여도 열린 blob이 있으면 SKIPPED로 닫지 말고 첨부만 처리한다
        SyntheticNotionExport.seed(8).pages(3).fanout(3).databases(0).attachmentsPerPage(1).parts(1)
                .write(exportDir);
        MigrationJob job = exportJob("workspace-retry");
        runner.runNow(job.getId(), NOW);
        migrations.start(ADMIN, job.getId(), NOW);
        wiki.failNextWith(400, "/raw");
        java.util.concurrent.atomic.AtomicLong tick = new java.util.concurrent.atomic.AtomicLong();
        worker.drain(job.getId(), 500, () -> NOW.plusSeconds(3600 * tick.incrementAndGet()));
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus())
                .isEqualTo(MigrationJobStatus.COMPLETED_WITH_WARNINGS);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_blob WHERE job_id = ? AND status = 'DEAD_LETTER'",
                Long.class, job.getId())).isEqualTo(1);
        Map<Long, Integer> revisions = new java.util.HashMap<>();
        wiki.pages().forEach(page -> revisions.put(page.id, page.revisions.size()));
        int uploadsBefore = wiki.rawUploads.get();

        com.platform.migrationservice.migration.dto.MigrationBlobRetryResponse response = blobRetry.retry(ADMIN,
                job.getId(), new com.platform.migrationservice.migration.dto.MigrationBlobRetryRequest(null, true, null));
        assertThat(response.affectedBlobs()).isEqualTo(1);
        worker.drain(job.getId(), 500, () -> NOW.plusSeconds(3600 * tick.incrementAndGet()));

        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
        assertThat(jdbc.queryForList("SELECT status FROM migration_blob WHERE job_id = ?", String.class, job.getId()))
                .containsOnly("COMPLETED");
        assertThat(wiki.rawUploads.get() - uploadsBefore).isEqualTo(1);
        assertThat(wiki.pages()).allSatisfy(page -> {
            assertThat(page.revisions).hasSize(revisions.get(page.id));
            assertThat(page.content).doesNotContain("](attachment:");
        });
    }

    @Test
    void DB_행_커서에서_이어_받아도_형제_순서를_이어_센다() {
        // Codex 72 #10 — data source 두 개, 첫 data source의 행을 넣은 직후 끊고 잇는다. 둘째 행이 순번 0을 다시 받으면 안 된다.
        Ids ids = seedNotion();
        java.util.LinkedHashMap<String, List<com.fasterxml.jackson.databind.JsonNode>> sourcesById = new java.util.LinkedHashMap<>();
        sourcesById.put(UUID.randomUUID().toString(), List.of(page(ids.row(), "첫 행", "green")));
        sourcesById.put(UUID.randomUUID().toString(), List.of(page(ids.row2(), "둘째 행", "default")));
        NOTION.putDatabase(ids.database(), sourcesById);
        MigrationJob job = apiJob("workspace-order", ids.root());
        Map<String, String> checkpoints = new java.util.concurrent.ConcurrentHashMap<>();
        java.util.Set<String> done = java.util.concurrent.ConcurrentHashMap.newKeySet();
        boolean[] stop = {false};
        boolean[] armed = {true};
        com.platform.migrationservice.migration.discovery.DiscoveryContext context =
                new com.platform.migrationservice.migration.discovery.DiscoveryContext() {
                    public long jobId() { return job.getId(); }
                    public Instant now() { return NOW; }
                    public MigrationSource source() { return sources.findById(job.getId()).orElseThrow(); }
                    public java.util.Optional<String> cursor(String key) { return java.util.Optional.ofNullable(checkpoints.get(key)); }
                    public boolean isDone(String key) { return done.contains(key); }
                    public int accept(String key, String next, List<com.platform.migrationservice.migration.discovery.DiscoveredItem> batch) {
                        checkpoints.put(key, next);
                        if (armed[0] && batch.stream().anyMatch(item -> ids.database().equals(item.parentExternalId()))) {
                            stop[0] = true;
                        }
                        return intake.upsertBatch(job.getId(), batch);
                    }
                    public int acceptBlobs(List<com.platform.migrationservice.migration.discovery.DiscoveredBlob> blobs) { return 0; }
                    public void markDone(String key, String last) { checkpoints.put(key, last); done.add(key); }
                    public void recordSourceName(String name) { }
                    public boolean keepGoing() { return !stop[0]; }
                };

        apiDiscovery.discover(context);
        assertThat(checkpoints.get(NotionApiDiscoverySource.EXPAND)).contains("\"accepted\":1");
        armed[0] = false;
        stop[0] = false;
        apiDiscovery.discover(context);

        assertThat(jdbc.queryForList("SELECT sibling_order FROM migration_item WHERE job_id = ? "
                        + "AND parent_external_id = ? ORDER BY sibling_order", Integer.class, job.getId(), ids.database()))
                .containsExactly(0, 1);
    }

    @Test
    void 큰_데이터베이스는_표만_상한에서_자르고_행_문서는_모두_옮긴다() throws Exception {
        // Codex 72 #4 — 행 전체 응답을 한 스냅샷에 모으면 힙이 행 수에 비례한다. 표는 상한까지만, 행은 하위 문서로 전부.
        Ids ids = seedNotion();
        int rowsBefore = apiExtract.tableRows;
        apiExtract.tableRows = 1;
        try {
            MigrationJob job = apiJob("workspace-capped", ids.root());
            runner.runNow(job.getId(), NOW);
            migrations.start(ADMIN, job.getId(), NOW);
            java.util.concurrent.atomic.AtomicLong tick = new java.util.concurrent.atomic.AtomicLong();
            worker.drain(job.getId(), 500, () -> NOW.plusSeconds(3600 * tick.incrementAndGet()));

            assertThat(wiki.pageCount()).isEqualTo(5);
            String table = wiki.page(targetOf("workspace-capped", ids.database())).content;
            assertThat(table).contains("[첫 행](").doesNotContain("[둘째 행](")
                    .contains("표에는 앞 1행만 담았습니다");
            assertThat(issueCodes(job.getId())).contains(NotionIssues.DATABASE_TABLE_CAPPED);
            assertThat(jobs.findById(job.getId()).orElseThrow().getStatus())
                    .isIn(MigrationJobStatus.COMPLETED, MigrationJobStatus.COMPLETED_WITH_WARNINGS);
        } finally {
            apiExtract.tableRows = rowsBefore;
        }
    }

    @Test
    void 같은_경로의_내보내기를_바꿔_끼운_델타는_캐시된_옛_세션이_아니라_새_파일을_읽는다() throws Exception {
        // Codex 72 #5 — 세션 캐시가 옛 아카이브를 돌려주면 델타가 "바뀐 것 0"으로 끝난다
        String page = "11111111-2222-4333-8444-555555555555";
        String compact = page.replace("-", "");
        java.util.function.Consumer<String> export = body -> {
            try {
                SyntheticNotionExport.zip(exportDir.resolve("Export-Part-1.zip"), zip -> put(zip,
                        "문서 " + compact + ".html",
                        "<html><head><title>문서</title></head><body><article id=\"" + page
                                + "\" class=\"page sans\"><header><h1 class=\"page-title\">문서</h1></header>"
                                + "<div class=\"page-body\"><p class=\"\">" + body + "</p></div></article></body></html>"));
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
        };
        export.accept("첫 본문");
        MigrationJob job = exportJob("workspace-delta");
        runner.runNow(job.getId(), NOW);
        migrations.start(ADMIN, job.getId(), NOW);
        java.util.concurrent.atomic.AtomicLong tick = new java.util.concurrent.atomic.AtomicLong();
        worker.drain(job.getId(), 500, () -> NOW.plusSeconds(3600 * tick.incrementAndGet()));
        long target = targetOf("workspace-delta", page);
        assertThat(wiki.page(target).content).contains("첫 본문");
        String oldRef = jdbc.queryForObject("SELECT payload_ref FROM migration_item WHERE job_id = ?", String.class,
                job.getId());

        // 같은 경로에 바뀐 내보내기 — 이 노드의 세션 캐시에는 옛 아카이브가 열려 있다
        export.accept("바뀐 본문이 훨씬 더 길어져서 zip 안 좌표도 달라진다");
        delta.startDelta(ADMIN, job.getId(), NOW.plusSeconds(3600 * tick.incrementAndGet()), true);
        worker.drain(job.getId(), 500, () -> NOW.plusSeconds(3600 * tick.incrementAndGet()));

        assertThat(wiki.page(target).content).contains("바뀐 본문").doesNotContain("첫 본문");
        assertThat(jdbc.queryForObject("SELECT payload_ref FROM migration_item WHERE job_id = ?", String.class,
                job.getId())).isNotEqualTo(oldRef);
    }

    /* ── 도구 ─────────────────────────────────────────────── */

    private long targetOf(String instance, String notionId) {
        return mappings.findBySourceKey(MigrationObjectMapping.sourceKeyFor(MigrationProvider.NOTION, instance,
                        notionId))
                .map(MigrationObjectMapping::getTargetPageId)
                .orElseThrow(() -> new AssertionError("object map 없음: " + notionId));
    }

    private List<String> issueCodes(long jobId) {
        return jdbc.queryForList("SELECT DISTINCT code FROM migration_issue WHERE job_id = ?", String.class, jobId);
    }

    private MigrationJob exportJob(String instance) {
        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.NOTION_EXPORT, instance, spaceId, ADMIN,
                MigrationJobMode.IMPORT));
        String relative = Path.of(sourceDir).relativize(exportDir).toString().replace('\\', '/');
        ObjectNode config = json.createObjectNode();
        config.putObject("location").put("kind", "MOUNT").put("path", relative);
        sources.save(MigrationSource.ofConfig(job.getId(), config.toString(), null));
        return job;
    }

    private MigrationJob apiJob(String instance, String rootId) {
        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.NOTION, instance, spaceId, ADMIN,
                MigrationJobMode.IMPORT));
        ObjectNode config = json.createObjectNode();
        config.putArray("rootPageIds").add(rootId);
        sources.save(MigrationSource.ofConfig(job.getId(), config.toString(), FakeNotionServer.TOKEN));
        return job;
    }

    record Ids(String root, String child, String database, String row, String row2, String image) {
    }

    private Ids seedNotion() {
        Ids ids = new Ids(UUID.randomUUID().toString(), UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), UUID.randomUUID().toString());
        NOTION.putPage(page(ids.root(), "API 루트", null));
        NOTION.putPage(page(ids.child(), "하위 문서", null));
        NOTION.putPage(page(ids.row(), "첫 행", "green"));
        NOTION.putPage(page(ids.row2(), "둘째 행", "default"));
        ObjectNode image = json.createObjectNode().put("type", "file");
        image.putObject("file").put("url", "https://stale.example/x.png").put("expiry_time", "2000-01-01T00:00:00Z");
        image.putArray("caption");
        image.put("name", "flow.png");
        NOTION.putFile(ids.image(), IMAGE);
        NOTION.putChildren(ids.root(), List.of(
                block(UUID.randomUUID().toString(), "paragraph", false, rich("루트 본문")),
                block(ids.child(), "child_page", true, json.createObjectNode().put("title", "하위 문서")),
                block(ids.database(), "child_database", false, json.createObjectNode().put("title", "작업")),
                block(ids.image(), "image", false, image)));
        NOTION.putChildren(ids.child(), List.of(block(UUID.randomUUID().toString(), "paragraph", false, rich("자식 본문"))));
        NOTION.putChildren(ids.row(), List.of());
        NOTION.putChildren(ids.row2(), List.of());
        NOTION.putDatabase(ids.database(), Map.of(UUID.randomUUID().toString(),
                List.of(page(ids.row(), "첫 행", "green"), page(ids.row2(), "둘째 행", "default"))));
        return ids;
    }

    private ObjectNode page(String id, String title, String statusColor) {
        ObjectNode page = json.createObjectNode().put("object", "page").put("id", id)
                .put("last_edited_time", "2026-11-20T00:00:00.000Z");
        ObjectNode properties = page.putObject("properties");
        properties.putObject("이름").put("id", "title").put("type", "title").putArray("title").add(text(title));
        if (statusColor != null) {
            ObjectNode status = properties.putObject("상태").put("id", "s").put("type", "status");
            status.putObject("status").put("name", "green".equals(statusColor) ? "완료" : "대기")
                    .put("color", statusColor);
        }
        return page;
    }

    private ObjectNode block(String id, String type, boolean hasChildren, ObjectNode body) {
        ObjectNode block = json.createObjectNode().put("object", "block").put("id", id).put("type", type)
                .put("has_children", hasChildren);
        block.set(type, body);
        return block;
    }

    private ObjectNode rich(String value) {
        ObjectNode body = json.createObjectNode();
        body.putArray("rich_text").add(text(value));
        return body;
    }

    private ObjectNode text(String value) {
        ObjectNode segment = json.createObjectNode().put("type", "text").put("plain_text", value);
        segment.putObject("text").put("content", value);
        segment.putObject("annotations").put("color", "default");
        return segment;
    }

    private static void put(java.util.zip.ZipOutputStream zip, String name, String body) {
        try {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(body.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    /**
     * 시계를 호출마다 1분씩 흘려 drain한다. 노션 API의 429(공유 속도 제한·가짜 서버 3/s 창)는 항목을 Retry-After만큼
     * 미루는데, 고정 시계면 그 항목이 영영 준비되지 않아 drain이 일찍 끝나고 결과가 실행마다 달라졌다(결정화).
     */
    private void drain(long jobId) {
        java.util.concurrent.atomic.AtomicLong tick = new java.util.concurrent.atomic.AtomicLong();
        worker.drain(jobId, 500, () -> NOW.plusSeconds(60 * tick.incrementAndGet()));
    }
}
