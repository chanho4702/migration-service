package com.platform.migrationservice.migration.notion.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 노션 공개 API를 대신하는 실제 HTTP 서버(JDK HttpServer) — 목 금지 규약(migration-service CLAUDE.md).
 *
 * <p>재현하는 규칙: {@code Notion-Version}·Bearer 검사, 목록 페이지네이션(page_size·start_cursor·
 * has_more·next_cursor), 3 rps 초과 시 429 + {@code Retry-After}(정수 초), 주입형 429/529/503/차단,
 * 데이터베이스 → data_sources → query, search 필터 값({@code page|data_source}), 파일 서명 URL 만료(403)
 * 와 Range(206). 노션 JSON 전체를 흉내 내지 않고 클라이언트·정규화기가 읽는 필드만 싣는다.</p>
 */
public class FakeNotionServer {

    public static final String TOKEN = "secret_test_token";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpServer server;
    private final Map<String, JsonNode> pages = new LinkedHashMap<>();
    private final Map<String, List<JsonNode>> children = new LinkedHashMap<>();
    private final Map<String, JsonNode> blocks = new HashMap<>();
    private final Map<String, List<String>> databaseSources = new HashMap<>();
    private final Map<String, List<JsonNode>> sourceRows = new HashMap<>();
    private final Set<String> truncatedSources = ConcurrentHashMap.newKeySet();
    private final Map<String, byte[]> fileBytes = new HashMap<>();
    private final Map<String, Instant> tokens = new ConcurrentHashMap<>();
    private final Map<String, String> tokenFile = new ConcurrentHashMap<>();
    private final Deque<Long> window = new ArrayDeque<>();
    private final Deque<int[]> injected = new ArrayDeque<>();
    private final List<String> requestLog = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger rateLimited = new AtomicInteger();
    private final AtomicInteger tokenCounter = new AtomicInteger();
    private volatile boolean expireNextToken;
    private volatile int maxObservedPerSecond;
    private volatile JsonNode lastSearchBody;

    public FakeNotionServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/", this::handleApi);
        server.createContext("/files/", this::handleFile);
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public void stop() {
        server.stop(0);
    }

    /* ── 시드 ─────────────────────────────────────────────── */

    public void putPage(JsonNode page) {
        pages.put(page.path("id").asText(), page);
    }

    public void putChildren(String parentId, List<JsonNode> list) {
        children.put(parentId, list);
        list.forEach(block -> blocks.put(block.path("id").asText(), block));
    }

    public void putDatabase(String databaseId, Map<String, List<JsonNode>> rowsBySource) {
        databaseSources.put(databaseId, new ArrayList<>(rowsBySource.keySet()));
        sourceRows.putAll(rowsBySource);
    }

    public void truncate(String dataSourceId) {
        truncatedSources.add(dataSourceId);
    }

    public void putFile(String blockId, byte[] bytes) {
        fileBytes.put(blockId, bytes);
    }

    /** 다음 n개 요청에 상태 코드(429/529/503)를 주입한다. retryAfter < 0이면 헤더 없음, -2면 차단 사유. */
    public void inject(int status, int retryAfterSeconds, int count) {
        for (int index = 0; index < count; index++) {
            injected.addLast(new int[]{status, retryAfterSeconds});
        }
    }

    /** 다음에 발급하는 파일 URL을 이미 만료된 것으로 만든다(받는 사이 만료). */
    public void expireNextIssuedFileUrl() {
        expireNextToken = true;
    }

    public List<String> requests() {
        return List.copyOf(requestLog);
    }

    public int rateLimitedCount() {
        return rateLimited.get();
    }

    public int maxObservedPerSecond() {
        return maxObservedPerSecond;
    }

    public JsonNode lastSearchBody() {
        return lastSearchBody;
    }

    /* ── 처리 ─────────────────────────────────────────────── */

    private void handleApi(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getRawPath();
            requestLog.add(exchange.getRequestMethod() + " " + path);
            if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                error(exchange, 401, "unauthorized", null);
                return;
            }
            if (!NotionApiSettings.PINNED_VERSION.equals(exchange.getRequestHeaders().getFirst("Notion-Version"))) {
                error(exchange, 400, "missing_version", null);
                return;
            }
            int[] injection;
            synchronized (injected) {
                injection = injected.pollFirst();
            }
            if (injection != null) {
                if (injection[1] == -2) {
                    ObjectNode body = errorBody(429, "rate_limited");
                    body.putObject("additional_data").put("rate_limit_reason", "public_api_request_blocked");
                    send(exchange, 429, body, null);
                } else {
                    error(exchange, injection[0], injection[0] == 529 ? "service_overload" : "rate_limited",
                            injection[1] >= 0 ? String.valueOf(injection[1]) : null);
                }
                return;
            }
            if (overRate()) {
                rateLimited.incrementAndGet();
                error(exchange, 429, "rate_limited", "1");
                return;
            }
            route(exchange, path);
        }
    }

    /**
     * 속도 창을 비운다 — 테스트마다 원본(통합)이 새로 시작하는 것처럼. 테스트마다 원본 id가 달라 엔진 리미터는 새
     * 버킷(1초 버스트)으로 시작하는데, 이 창에 앞 테스트의 요청이 남아 있으면 첫 요청부터 429를 맞는다.
     */
    public void resetRateWindow() {
        synchronized (window) {
            window.clear();
        }
    }

    /** 1초 창에 3건 초과면 429. 관측 최대치도 기록한다. */
    private boolean overRate() {
        long now = System.nanoTime();
        synchronized (window) {
            while (!window.isEmpty() && now - window.peekFirst() > 1_000_000_000L) {
                window.pollFirst();
            }
            window.addLast(now);
            maxObservedPerSecond = Math.max(maxObservedPerSecond, window.size());
            return window.size() > 3;
        }
    }

    private void route(HttpExchange exchange, String path) throws IOException {
        String[] parts = path.substring("/v1/".length()).split("/");
        Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
        switch (parts[0]) {
            case "pages" -> {
                JsonNode page = pages.get(parts[1]);
                if (page == null) {
                    error(exchange, 404, "object_not_found", null);
                } else if (parts.length == 4 && "properties".equals(parts[2])) {
                    String propertyId = URLDecoder.decode(parts[3], StandardCharsets.UTF_8);
                    JsonNode property = findProperty(page, propertyId);
                    if (property == null) {
                        error(exchange, 404, "object_not_found", null);
                        return;
                    }
                    ObjectNode item = withFreshFiles(property, parts[1]).deepCopy();
                    item.put("object", "property_item");
                    send(exchange, 200, item, null);
                } else {
                    send(exchange, 200, page, null);
                }
            }
            case "blocks" -> {
                if (parts.length == 3 && "children".equals(parts[2])) {
                    List<JsonNode> list = children.get(parts[1]);
                    if (list == null) {
                        error(exchange, 404, "object_not_found", null);
                        return;
                    }
                    send(exchange, 200, list(list, query), null);
                } else {
                    JsonNode block = blocks.get(parts[1]);
                    if (block == null) {
                        error(exchange, 404, "object_not_found", null);
                    } else {
                        send(exchange, 200, withFreshFiles(block, parts[1]), null);
                    }
                }
            }
            case "databases" -> {
                List<String> sources = databaseSources.get(parts[1]);
                if (sources == null) {
                    error(exchange, 404, "object_not_found", null);
                    return;
                }
                ObjectNode database = JSON.createObjectNode().put("object", "database").put("id", parts[1]);
                ArrayNode array = database.putArray("data_sources");
                sources.forEach(source -> array.addObject().put("id", source).put("name", "source " + source));
                send(exchange, 200, database, null);
            }
            case "data_sources" -> {
                List<JsonNode> rows = sourceRows.get(parts[1]);
                if (rows == null) {
                    error(exchange, 404, "object_not_found", null);
                    return;
                }
                if (parts.length == 3 && "query".equals(parts[2])) {
                    JsonNode body = JSON.readTree(exchange.getRequestBody());
                    Map<String, String> paging = new HashMap<>();
                    if (body.hasNonNull("start_cursor")) {
                        paging.put("start_cursor", body.path("start_cursor").asText());
                    }
                    paging.put("page_size", body.path("page_size").asText("100"));
                    ObjectNode response = list(rows, paging);
                    response.put("type", "page_or_data_source");
                    if (truncatedSources.contains(parts[1]) && !response.path("has_more").asBoolean()) {
                        response.putObject("request_status").put("incomplete_reason", "query_result_limit_reached");
                    }
                    send(exchange, 200, response, null);
                } else {
                    ObjectNode source = JSON.createObjectNode().put("object", "data_source").put("id", parts[1]);
                    source.putObject("properties").putObject("이름").put("type", "title");
                    send(exchange, 200, source, null);
                }
            }
            case "search" -> {
                JsonNode body = JSON.readTree(exchange.getRequestBody());
                lastSearchBody = body;
                String value = body.path("filter").path("value").asText("");
                if (!"page".equals(value) && !"data_source".equals(value)) {
                    error(exchange, 400, "validation_error", null);
                    return;
                }
                List<JsonNode> results = new ArrayList<>(pages.values());
                Map<String, String> paging = new HashMap<>();
                if (body.hasNonNull("start_cursor")) {
                    paging.put("start_cursor", body.path("start_cursor").asText());
                }
                paging.put("page_size", body.path("page_size").asText("100"));
                send(exchange, 200, list(results, paging), null);
            }
            default -> error(exchange, 404, "invalid_request_url", null);
        }
    }

    private void handleFile(HttpExchange exchange) throws IOException {
        try (exchange) {
            String[] parts = exchange.getRequestURI().getRawPath().split("/");
            String token = parts.length > 2 ? parts[2] : "";
            Instant expiry = tokens.get(token);
            if (expiry == null || expiry.isBefore(Instant.now())) {
                byte[] body = "<Error><Code>AccessDenied</Code><Message>Request has expired</Message></Error>"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(403, body.length);
                exchange.getResponseBody().write(body);
                return;
            }
            byte[] bytes = fileBytes.get(tokenFile.get(token));
            String range = exchange.getRequestHeaders().getFirst("Range");
            int start = 0;
            int status = 200;
            if (range != null && range.startsWith("bytes=")) {
                start = Integer.parseInt(range.substring(6, range.indexOf('-')));
                status = 206;
            }
            int length = bytes.length - start;
            exchange.getResponseHeaders().add("Content-Length", String.valueOf(length));
            exchange.sendResponseHeaders(status, length);
            exchange.getResponseBody().write(bytes, start, length);
        }
    }

    /** 파일 블록·files 속성 응답에 새 서명 URL(1시간)을 싣는다 — 노션처럼 조회할 때마다 바뀐다. */
    private JsonNode withFreshFiles(JsonNode node, String ownerId) {
        String type = node.path("type").asText("");
        JsonNode body = node.path(type);
        if (body.isObject() && "file".equals(body.path("type").asText(""))) {
            ObjectNode copy = node.deepCopy();
            ((ObjectNode) copy.path(type).path("file")).setAll(signed(ownerId, body.path("name").asText("file")));
            return copy;
        }
        if ("files".equals(type)) {
            ObjectNode copy = node.deepCopy();
            int index = 0;
            for (JsonNode file : copy.path("files")) {
                if ("file".equals(file.path("type").asText())) {
                    ((ObjectNode) file.path("file")).setAll(signed(ownerId + "#" + index, file.path("name").asText()));
                }
                index++;
            }
            return copy;
        }
        return node;
    }

    private ObjectNode signed(String fileKey, String name) {
        String token = "t" + tokenCounter.incrementAndGet();
        Instant expiry = expireNextToken ? Instant.now().minusSeconds(1) : Instant.now().plusSeconds(3600);
        expireNextToken = false;
        tokens.put(token, expiry);
        tokenFile.put(token, fileKey);
        ObjectNode file = JSON.createObjectNode();
        file.put("url", baseUrl() + "/files/" + token + "/" + name + "?X-Amz-Signature=fake");
        file.put("expiry_time", Instant.now().plusSeconds(3600).toString());
        return file;
    }

    private static JsonNode findProperty(JsonNode page, String propertyId) {
        for (JsonNode property : page.path("properties")) {
            if (propertyId.equals(URLDecoder.decode(property.path("id").asText(), StandardCharsets.UTF_8))) {
                return property;
            }
        }
        return null;
    }

    private static ObjectNode list(List<JsonNode> all, Map<String, String> query) {
        int size = Math.min(100, Integer.parseInt(query.getOrDefault("page_size", "100")));
        int start = query.containsKey("start_cursor") ? Integer.parseInt(query.get("start_cursor").substring(2)) : 0;
        int end = Math.min(all.size(), start + size);
        ObjectNode response = JSON.createObjectNode();
        response.put("object", "list");
        ArrayNode results = response.putArray("results");
        all.subList(start, end).forEach(results::add);
        boolean more = end < all.size();
        response.put("has_more", more);
        if (more) {
            response.put("next_cursor", "c-" + end);
        } else {
            response.putNull("next_cursor");
        }
        response.put("type", "block");
        return response;
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> out = new HashMap<>();
        if (raw == null) {
            return out;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                out.put(pair.substring(0, eq), URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    private static ObjectNode errorBody(int status, String code) {
        return JSON.createObjectNode().put("object", "error").put("status", status).put("code", code)
                .put("message", code);
    }

    private static void error(HttpExchange exchange, int status, String code, String retryAfter) throws IOException {
        send(exchange, status, errorBody(status, code), retryAfter);
    }

    private static void send(HttpExchange exchange, int status, JsonNode body, String retryAfter) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        if (retryAfter != null) {
            exchange.getResponseHeaders().add("Retry-After", retryAfter);
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
