package com.platform.migrationservice.migration.notion.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.ir.DocumentIrMarkdownContext;
import com.platform.migrationservice.migration.ir.DocumentIrMarkdownWriter;
import com.platform.migrationservice.migration.ir.DocumentIrValidator;
import com.platform.migrationservice.migration.normalization.DocumentIrAssetRole;
import com.platform.migrationservice.migration.normalization.ResolvedMigrationAsset;
import com.platform.migrationservice.migration.notion.NotionNormalizationRequest;
import com.platform.migrationservice.migration.notion.NotionNormalizationResult;
import com.platform.migrationservice.migration.notion.NotionPageSnapshotNormalizer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 노션 API 클라이언트·블록 수집·data source·파일 위치를 실제 HTTP 가짜 서버로 검증한다(목 금지).
 * 속도 제한 테스트는 실제 시계로 돈다 — 2.5 rps에서 3 rps 창을 넘지 않는지가 요점이다(AC-8.1).
 */
class NotionApiClientTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PAGE = "aaaaaaaa-0000-4000-8000-000000000001";
    private static final String TOGGLE = "bbbbbbbb-0000-4000-8000-000000000001";
    private static final String NESTED = "bbbbbbbb-0000-4000-8000-000000000002";
    private static final String CHILD_PAGE = "cccccccc-0000-4000-8000-000000000001";
    private static final String TABLE = "dddddddd-0000-4000-8000-000000000001";
    private static final String IMAGE = "eeeeeeee-0000-4000-8000-000000000001";

    private FakeNotionServer server;

    @BeforeEach
    void start() throws Exception {
        server = new FakeNotionServer();
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    @Test
    void 블록_트리를_체크포인트로_끊어_수집하고_정규화기가_그대로_읽는다() throws Exception {
        seedPage();
        NotionApiClient client = client(2.5, new RecordingSleeper());
        NotionBlockTreeCrawler crawler = new NotionBlockTreeCrawler(client);
        InMemoryNotionSnapshot snapshot = new InMemoryNotionSnapshot(JSON);

        NotionCrawlState state = NotionBlockTreeCrawler.start(PAGE);
        int steps = 0;
        while (!state.done()) {
            state = crawler.step(state, snapshot, 2);
            // 체크포인트는 원장에 JSON으로 실린다 — 왕복해도 이어서 돈다
            state = JSON.readValue(JSON.writeValueAsString(state), NotionCrawlState.class);
            steps++;
        }

        assertThat(steps).isGreaterThan(2);
        assertThat(server.requests()).noneMatch(request -> request.contains(CHILD_PAGE));
        assertThat(server.rateLimitedCount()).isZero();
        assertThat(server.maxObservedPerSecond()).isLessThanOrEqualTo(3);
        assertThat(state.blocks()).isEqualTo(236 + 2 + 2);
        // 위치만 모은다(URL 아님): files 속성 하나 + 이미지 블록 하나
        assertThat(snapshot.fileLocators()).extracting(NotionFileLocator::toLocatorString).containsExactly(
                "notion-file:page=" + PAGE + ";property=f%3Ax;index=0",
                "notion-file:block=" + IMAGE + ";page=" + PAGE);

        DocumentIrValidator validator = new DocumentIrValidator(JSON);
        NotionNormalizationResult result = new NotionPageSnapshotNormalizer(JSON, validator)
                .normalize(new NotionNormalizationRequest(snapshot.snapshot(), "workspace-1",
                        Instant.parse("2026-11-22T00:00:00Z"), "a".repeat(64), "payload://1",
                        Map.of(IMAGE, new ResolvedMigrationAsset("media-1", null, "flow.png", "image/png", 3,
                                "b".repeat(64), DocumentIrAssetRole.INLINE))));
        String md = new DocumentIrMarkdownWriter().write(result.documentIr(), DocumentIrMarkdownContext.none()).markdown();

        assertThat(md).contains(":::details[펼치기]\n안쪽 1\n\n안쪽 2\n:::");
        assertThat(md).contains("| 이름 | 값 |\n| --- | --- |\n| 가 | 1 |");
        assertThat(md).contains("[하위 페이지](notion-page:" + CHILD_PAGE + ")");
        assertThat(md).contains("![](attachment:flow.png)");
        assertThat(md).contains("문단 229");
        assertThat(md).contains("$$ E = mc^2 $$");
        assertThat(md).contains("::bookmark{url=\"https://example.com\" title=\"예시\"}");
        assertThat(md).startsWith(":::properties\n\n| 속성 | 값 |\n| --- | --- |\n| 상태 | :status[진행 중]{.info} |");
    }

    @Test
    void 짧은_Retry_After는_그_자리에서_기다렸다_이어간다() {
        seedPage();
        server.inject(429, 1, 1);
        RecordingSleeper sleeper = new RecordingSleeper();
        RecordingBudget budget = new RecordingBudget();
        NotionApiClient client = new NotionApiClient(settings(2.5, 3), budget, JSON, sleeper);

        JsonNode page = client.retrievePage(PAGE);

        assertThat(page.path("id").asText()).isEqualTo(PAGE);
        assertThat(sleeper.sleeps).containsExactly(Duration.ofSeconds(1));
        assertThat(budget.throttles).containsExactly(Duration.ofSeconds(1));
    }

    @Test
    void 긴_Retry_After나_횟수_초과는_THROTTLED로_올려_원장이_미룬다() {
        seedPage();
        server.inject(429, 120, 1);
        RecordingSleeper sleeper = new RecordingSleeper();
        NotionApiClient client = new NotionApiClient(settings(2.5, 3), new RecordingBudget(), JSON, sleeper);

        assertThatThrownBy(() -> client.retrievePage(PAGE))
                .isInstanceOfSatisfying(NotionApiException.class, error -> {
                    assertThat(error.kind()).isEqualTo(NotionApiException.Kind.THROTTLED);
                    assertThat(error.retryAfter()).isEqualTo(Duration.ofSeconds(120));
                    assertThat(error.retryable()).isTrue();
                });
        assertThat(sleeper.sleeps).isEmpty();

        server.inject(529, 0, 2);
        NotionApiClient noRetry = new NotionApiClient(settings(2.5, 1), new RecordingBudget(), JSON, sleeper);
        assertThatThrownBy(() -> noRetry.retrievePage(PAGE))
                .isInstanceOfSatisfying(NotionApiException.class,
                        error -> assertThat(error.status()).isEqualTo(529));
    }

    @Test
    void 상태_503은_속도_제한으로_다뤄_Retry_After를_따르고_예산에_알린다() {
        // Codex 65 P1 — 503을 UNAVAILABLE(시도 횟수 소모)로 두면 노션이 바쁠 때 문서가 데드레터로 간다
        seedPage();
        server.inject(503, 120, 1);
        RecordingSleeper sleeper = new RecordingSleeper();
        RecordingBudget budget = new RecordingBudget();
        NotionApiClient client = new NotionApiClient(settings(2.5, 3), budget, JSON, sleeper);

        assertThatThrownBy(() -> client.retrievePage(PAGE))
                .isInstanceOfSatisfying(NotionApiException.class, error -> {
                    assertThat(error.kind()).isEqualTo(NotionApiException.Kind.THROTTLED);
                    assertThat(error.status()).isEqualTo(503);
                    assertThat(error.retryAfter()).isEqualTo(Duration.ofSeconds(120));
                });
        assertThat(budget.throttles).containsExactly(Duration.ofSeconds(120));

        server.inject(503, 1, 1);
        assertThat(client.retrievePage(PAGE).path("id").asText()).isEqualTo(PAGE);
        assertThat(sleeper.sleeps).containsExactly(Duration.ofSeconds(1));
    }

    @Test
    void 이름_없는_파일은_URL_경로나_위치에서_고유한_이름을_얻는다() {
        assertThat(NotionFileLocator.fileNameFromUrl(
                "https://prod-files-secure.s3.us-west-2.amazonaws.com/ws/abc/%EB%8F%84%EC%8B%9D.png?X-Amz-Signature=x"))
                .isEqualTo("도식.png");
        assertThat(NotionFileLocator.fileNameFromUrl("not a url ::")).isEmpty();
        NotionFileLocator block = new NotionFileLocator(PAGE, "12345678-90ab-4cde-8f01-234567890abc", null, 0, null);
        NotionFileLocator property = new NotionFileLocator(PAGE, null, "a%3Bb", 2, null);
        assertThat(block.fallbackName()).isEqualTo("file-1234567890ab");
        assertThat(property.fallbackName()).isEqualTo("file-a3Bb-2");
    }

    @Test
    void 차단_사유는_재시도하지_않고_404_401은_종류를_나눈다() {
        seedPage();
        server.inject(429, -2, 1);
        RecordingSleeper sleeper = new RecordingSleeper();
        NotionApiClient client = new NotionApiClient(settings(2.5, 3), new RecordingBudget(), JSON, sleeper);
        int before = server.requests().size();

        assertThatThrownBy(() -> client.retrievePage(PAGE))
                .isInstanceOfSatisfying(NotionApiException.class, error -> {
                    assertThat(error.kind()).isEqualTo(NotionApiException.Kind.BLOCKED);
                    assertThat(error.retryable()).isFalse();
                });
        assertThat(server.requests().size() - before).isEqualTo(1);

        assertThatThrownBy(() -> client.retrievePage("ffffffff-0000-4000-8000-000000000009"))
                .isInstanceOfSatisfying(NotionApiException.class,
                        error -> assertThat(error.kind()).isEqualTo(NotionApiException.Kind.NOT_FOUND));
        NotionApiClient wrongToken = new NotionApiClient(new NotionApiSettings(URI.create(server.baseUrl()), "wrong",
                null, 2.5, 0, null, null, null), new RecordingBudget(), JSON, sleeper);
        assertThatThrownBy(() -> wrongToken.retrievePage(PAGE))
                .isInstanceOfSatisfying(NotionApiException.class, error -> {
                    assertThat(error.kind()).isEqualTo(NotionApiException.Kind.UNAUTHORIZED);
                    assertThat(error.getMessage()).doesNotContain("wrong").doesNotContain(PAGE);
                });
    }

    @Test
    void 일시적_5xx는_백오프로_다시_부른다() {
        seedPage();
        server.inject(503, -1, 2);
        RecordingSleeper sleeper = new RecordingSleeper();
        NotionApiClient client = new NotionApiClient(settings(2.5, 3), new RecordingBudget(), JSON, sleeper);

        assertThat(client.retrievePage(PAGE).path("id").asText()).isEqualTo(PAGE);
        assertThat(sleeper.sleeps).hasSize(2);
        assertThat(sleeper.sleeps).allMatch(duration -> duration.compareTo(Duration.ofSeconds(30)) < 0);
    }

    @Test
    void 데이터베이스는_모든_data_source를_커서로_읽고_1만건_절단을_알린다() {
        String database = "99999999-0000-4000-8000-000000000001";
        String first = "99999999-0000-4000-8000-0000000000a1";
        String second = "99999999-0000-4000-8000-0000000000a2";
        Map<String, List<JsonNode>> rows = new LinkedHashMap<>();
        rows.put(first, rows(3, "a"));
        rows.put(second, rows(150, "b"));
        server.putDatabase(database, rows);
        server.truncate(second);
        NotionDataSourceReader reader = new NotionDataSourceReader(client(2.5, new RecordingSleeper()));

        List<String> truncated = new ArrayList<>();
        List<JsonNode> all = reader.allRows(database, truncated);

        assertThat(reader.dataSources(database)).extracting(NotionDataSourceReader.DataSourceRef::id)
                .containsExactly(first, second);
        assertThat(all).hasSize(153);
        assertThat(truncated).containsExactly(second);
        assertThat(server.requests()).filteredOn(request -> request.endsWith(second + "/query")).hasSize(2);
        assertThat(server.rateLimitedCount()).isZero();
    }

    @Test
    void 검색은_data_source_필터와_last_edited_time_내림차순을_보낸다() {
        seedPage();
        NotionApiClient client = client(2.5, new RecordingSleeper());

        JsonNode result = client.search(null, "data_source");

        assertThat(result.path("results")).hasSize(1);
        assertThat(server.lastSearchBody().path("filter").path("value").asText()).isEqualTo("data_source");
        assertThat(server.lastSearchBody().path("sort").path("timestamp").asText()).isEqualTo("last_edited_time");
        assertThat(server.lastSearchBody().path("sort").path("direction").asText()).isEqualTo("descending");
        assertThatThrownBy(() -> client.search(null, "database")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 파일은_위치로_다시_조회해_만료된_URL을_회복하고_Range로_이어받는다() throws Exception {
        seedPage();
        byte[] bytes = "PNG-파일-본문-0123456789".getBytes(StandardCharsets.UTF_8);
        server.putFile(IMAGE, bytes);
        NotionApiClient client = client(2.5, new RecordingSleeper());
        NotionFileDownloader downloader = new NotionFileDownloader(new NotionFileSourceResolver.Api(client),
                new NotionRequestBudget.LocalTokenBucket(20), List.of("127.0.0.1"), Duration.ofSeconds(10),
                Clock.systemUTC());
        NotionFileLocator locator = NotionFileLocator.parse(
                new NotionFileLocator(PAGE, IMAGE, null, 0, null).toLocatorString());

        server.expireNextIssuedFileUrl();
        try (InputStream body = downloader.open(locator, 0).body()) {
            assertThat(body.readAllBytes()).isEqualTo(bytes);
        }
        assertThat(server.requests()).filteredOn(request -> request.equals("GET /v1/blocks/" + IMAGE)).hasSize(2);

        NotionFileDownloader.OpenedFile resumed = downloader.open(locator, 10);
        try (InputStream body = resumed.body()) {
            assertThat(resumed.resumed()).isTrue();
            assertThat(body.readAllBytes()).isEqualTo(java.util.Arrays.copyOfRange(bytes, 10, bytes.length));
        }
    }

    @Test
    void 속성_파일도_위치로_받고_허용_밖_호스트와_외부_파일은_받지_않는다() throws Exception {
        seedPage();
        byte[] bytes = "속성 첨부".getBytes(StandardCharsets.UTF_8);
        server.putFile(PAGE + "#0", bytes);
        NotionApiClient client = client(2.5, new RecordingSleeper());
        NotionFileLocator locator = NotionFileLocator.fromPageProperties(JSON.readTree(
                JSON.writeValueAsString(client.retrievePage(PAGE)))).getFirst();
        assertThat(locator.toLocatorString()).isEqualTo("notion-file:page=" + PAGE + ";property=f%3Ax;index=0");

        NotionFileDownloader downloader = new NotionFileDownloader(new NotionFileSourceResolver.Api(client),
                new NotionRequestBudget.LocalTokenBucket(20), List.of("127.0.0.1"), Duration.ofSeconds(10),
                Clock.systemUTC());
        try (InputStream body = downloader.open(NotionFileLocator.parse(locator.toLocatorString()), 0).body()) {
            assertThat(body.readAllBytes()).isEqualTo(bytes);
        }

        NotionFileDownloader evil = new NotionFileDownloader(
                ignored -> new NotionFileSourceResolver.NotionFileSource("https://evil.example.com/x", null, false, "x"),
                new NotionRequestBudget.LocalTokenBucket(20), NotionApiSettings.DEFAULT_FILE_HOSTS,
                Duration.ofSeconds(5), Clock.systemUTC());
        assertThatThrownBy(() -> evil.open(locator, 0))
                .isInstanceOfSatisfying(NotionApiException.class,
                        error -> assertThat(error.notionCode()).isEqualTo("file_host_not_allowed"));
        NotionFileDownloader external = new NotionFileDownloader(
                ignored -> new NotionFileSourceResolver.NotionFileSource("https://cdn.example.com/a.png", null, true, "a"),
                new NotionRequestBudget.LocalTokenBucket(20), NotionApiSettings.DEFAULT_FILE_HOSTS,
                Duration.ofSeconds(5), Clock.systemUTC());
        assertThatThrownBy(() -> external.open(locator, 0))
                .isInstanceOfSatisfying(NotionApiException.class,
                        error -> assertThat(error.notionCode()).isEqualTo("external_file"));
    }

    @Test
    void 설정은_3rps를_넘지_못하고_토큰을_드러내지_않는다() {
        assertThatThrownBy(() -> new NotionApiSettings(URI.create("https://api.notion.com"), "t", null, 3.5, 3,
                null, null, null)).isInstanceOf(IllegalArgumentException.class);
        NotionApiSettings settings = NotionApiSettings.defaults(URI.create("https://api.notion.com"), "secret_x");
        assertThat(settings.toString()).doesNotContain("secret_x");
        assertThat(settings.notionVersion()).isEqualTo(NotionPageSnapshotNormalizer.NOTION_API_VERSION);
        assertThatThrownBy(() -> NotionApiClient.id("../../v1/users")).isInstanceOf(IllegalArgumentException.class);
    }

    /* ── 시드 ─────────────────────────────────────────────── */

    private void seedPage() {
        ObjectNode page = JSON.createObjectNode();
        page.put("object", "page").put("id", PAGE).put("last_edited_time", "2026-11-20T00:00:00.000Z");
        ObjectNode properties = page.putObject("properties");
        properties.putObject("이름").put("id", "title").put("type", "title").putArray("title")
                .add(text("API 페이지"));
        ObjectNode status = properties.putObject("상태").put("id", "s%3Ax").put("type", "status");
        status.putObject("status").put("name", "진행 중").put("color", "blue");
        ObjectNode files = properties.putObject("첨부").put("id", "f%3Ax").put("type", "files");
        ObjectNode file = files.putArray("files").addObject().put("type", "file").put("name", "spec.pdf");
        file.putObject("file").put("url", "https://stale.example/x").put("expiry_time", "2000-01-01T00:00:00Z");
        server.putPage(page);

        List<JsonNode> top = new ArrayList<>();
        for (int index = 0; index < 230; index++) {
            top.add(block("10000000-0000-4000-8000-" + String.format("%012d", index), "paragraph", false,
                    richBody("문단 " + index)));
        }
        ObjectNode toggleBody = richBody("펼치기");
        top.add(block(TOGGLE, "toggle", true, toggleBody));
        ObjectNode childPage = JSON.createObjectNode().put("title", "하위 페이지");
        top.add(block(CHILD_PAGE, "child_page", true, childPage));
        ObjectNode tableBody = JSON.createObjectNode().put("table_width", 2).put("has_column_header", true)
                .put("has_row_header", false);
        top.add(block(TABLE, "table", true, tableBody));
        ObjectNode imageBody = JSON.createObjectNode().put("type", "file");
        imageBody.putObject("file").put("url", "https://stale.example/img").put("expiry_time", "2000-01-01T00:00:00Z");
        imageBody.putArray("caption");
        top.add(block(IMAGE, "image", false, imageBody));
        top.add(block("20000000-0000-4000-8000-000000000001", "equation", false,
                JSON.createObjectNode().put("expression", "E = mc^2")));
        ObjectNode bookmark = JSON.createObjectNode().put("url", "https://example.com");
        bookmark.putArray("caption").add(text("예시"));
        top.add(block("20000000-0000-4000-8000-000000000002", "bookmark", false, bookmark));
        // 루트 자식 236개(문단 230 + 토글·하위 페이지·표·이미지·수식·북마크) → 100/100/36 세 장
        server.putChildren(PAGE, top);

        server.putChildren(TOGGLE, List.of(
                block(NESTED, "paragraph", false, richBody("안쪽 1")),
                block("bbbbbbbb-0000-4000-8000-000000000003", "paragraph", false, richBody("안쪽 2"))));
        ArrayNode header = JSON.createArrayNode();
        header.addArray().add(text("이름"));
        header.addArray().add(text("값"));
        ArrayNode row = JSON.createArrayNode();
        row.addArray().add(text("가"));
        row.addArray().add(text("1"));
        server.putChildren(TABLE, List.of(
                block("dddddddd-0000-4000-8000-000000000002", "table_row", false, cells(header)),
                block("dddddddd-0000-4000-8000-000000000003", "table_row", false, cells(row))));
    }

    private static ObjectNode cells(ArrayNode cells) {
        ObjectNode body = JSON.createObjectNode();
        body.set("cells", cells);
        return body;
    }

    private static List<JsonNode> rows(int count, String prefix) {
        List<JsonNode> rows = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            rows.add(JSON.createObjectNode().put("object", "page").put("id", prefix + index));
        }
        return rows;
    }

    private static ObjectNode block(String id, String type, boolean hasChildren, ObjectNode body) {
        ObjectNode block = JSON.createObjectNode();
        block.put("object", "block").put("id", id).put("type", type).put("has_children", hasChildren);
        block.set(type, body);
        return block;
    }

    private static ObjectNode richBody(String value) {
        ObjectNode body = JSON.createObjectNode();
        body.putArray("rich_text").add(text(value));
        return body;
    }

    private static ObjectNode text(String value) {
        ObjectNode segment = JSON.createObjectNode();
        segment.put("type", "text").put("plain_text", value);
        segment.putObject("text").put("content", value);
        segment.putObject("annotations").put("color", "default");
        return segment;
    }

    private NotionApiClient client(double rps, RecordingSleeper sleeper) {
        return new NotionApiClient(settings(rps, 3), new NotionRequestBudget.LocalTokenBucket(rps), JSON, sleeper);
    }

    private NotionApiSettings settings(double rps, int retries) {
        return new NotionApiSettings(URI.create(server.baseUrl()), FakeNotionServer.TOKEN, null, rps, retries,
                Duration.ofSeconds(5), Duration.ofSeconds(10), null);
    }

    static final class RecordingSleeper implements NotionApiClient.Sleeper {
        final List<Duration> sleeps = new CopyOnWriteArrayList<>();

        @Override
        public void sleep(Duration duration) {
            sleeps.add(duration);
        }
    }

    static final class RecordingBudget implements NotionRequestBudget {
        final List<Duration> throttles = new CopyOnWriteArrayList<>();

        @Override
        public void acquire() {
        }

        @Override
        public void onThrottled(Duration retryAfter) {
            throttles.add(retryAfter);
        }
    }
}
