package com.platform.migrationservice.migration.notion.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.notion.export.NotionExportIds;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 노션 공개 API 읽기 클라이언트(W8). 쓰기는 하지 않는다.
 *
 * <h2>지키는 규칙(근거: developers.notion.com reference — request-limits·get-block-children·
 * upgrade-guide-2025-09-03·file-object, 2026-11 확인)</h2>
 * <ul>
 *   <li>{@code Notion-Version}은 {@link NotionApiSettings#PINNED_VERSION} 고정. 노션은 추가 변경을 모든 버전에
 *       동시에 넣으므로 버전을 올리지 않아도 새 블록 타입이 올 수 있다 — 정규화기가 모르는 타입을 opaque로 남긴다.</li>
 *   <li>요청마다 {@link NotionRequestBudget#acquire()}(기본 2.5 rps). 429 {@code rate_limited}와 529
 *       {@code service_overload}는 {@code Retry-After}(정수 초)를 지켜 기다리고, 너무 길거나 횟수를 넘으면
 *       {@link NotionApiException.Kind#THROTTLED}로 올려 원장이 미룬다. {@code public_api_request_blocked}는 재시도 금지.</li>
 *   <li>5xx(500/502/503/504)·연결 실패는 읽기 요청이라 재시도한다 — full jitter 지수 백오프.</li>
 *   <li>커서는 불투명 문자열로 그대로 돌려준다. 응답이 준 URL·리다이렉트를 따라가지 않는다(SSRF) —
 *       주소는 {@code baseUrl} + 고정 경로 + 검증한 id로만 만든다.</li>
 *   <li>2025-09-03 이후 데이터베이스는 data source 컨테이너다: 행은 {@link #queryDataSource}로 data source마다
 *       읽는다. 데이터베이스 id 하나만 질의하면 일부 행이 빠진다.</li>
 * </ul>
 */
public class NotionApiClient {

    /** 목록 API의 최대 page_size(노션 pagination 문서: 1~100). */
    public static final int PAGE_SIZE = 100;
    private static final Duration BACKOFF_BASE = Duration.ofSeconds(1);
    private static final Duration BACKOFF_CAP = Duration.ofSeconds(30);

    private final NotionApiSettings settings;
    private final NotionRequestBudget budget;
    private final ObjectMapper objectMapper;
    private final HttpClient http;
    private final Sleeper sleeper;

    public NotionApiClient(NotionApiSettings settings, NotionRequestBudget budget, ObjectMapper objectMapper) {
        this(settings, budget, objectMapper, Sleeper.SYSTEM);
    }

    public NotionApiClient(NotionApiSettings settings, NotionRequestBudget budget, ObjectMapper objectMapper,
                           Sleeper sleeper) {
        this.settings = settings;
        this.budget = budget;
        this.objectMapper = objectMapper;
        this.sleeper = sleeper;
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(settings.requestTimeout())
                .build();
    }

    public NotionApiSettings settings() {
        return settings;
    }

    /* ── 엔드포인트 ─────────────────────────────────────────── */

    public JsonNode retrievePage(String pageId) {
        return get("/v1/pages/" + id(pageId));
    }

    /** 페이지 속성 하나 — 25개를 넘는 relation·people 등은 이 엔드포인트로 페이지네이션해야 전부 나온다. */
    public JsonNode retrievePageProperty(String pageId, String propertyId, String cursor) {
        String query = "?page_size=" + PAGE_SIZE + (cursor == null ? "" : "&start_cursor=" + encode(cursor));
        return get("/v1/pages/" + id(pageId) + "/properties/" + propertyId(propertyId) + query);
    }

    public JsonNode retrieveBlock(String blockId) {
        return get("/v1/blocks/" + id(blockId));
    }

    /** 한 단계 자식만, 최대 100개씩. {@code has_children} 블록은 호출자가 다시 부른다. */
    public JsonNode listBlockChildren(String blockId, String cursor) {
        String query = "?page_size=" + PAGE_SIZE + (cursor == null ? "" : "&start_cursor=" + encode(cursor));
        return get("/v1/blocks/" + id(blockId) + "/children" + query);
    }

    /** 데이터베이스 컨테이너 — {@code data_sources[]{id,name}}를 담는다. */
    public JsonNode retrieveDatabase(String databaseId) {
        return get("/v1/databases/" + id(databaseId));
    }

    /** data source — 속성 스키마({@code properties})를 담는다. */
    public JsonNode retrieveDataSource(String dataSourceId) {
        return get("/v1/data_sources/" + id(dataSourceId));
    }

    /**
     * data source 행 질의. 결과는 최대 1만 건에서 끊길 수 있다({@code request_status.incomplete_reason
     * = query_result_limit_reached}) — 호출자({@link NotionDataSourceReader})가 이슈로 남긴다.
     */
    public JsonNode queryDataSource(String dataSourceId, String cursor, JsonNode filter) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("page_size", PAGE_SIZE);
        if (cursor != null) {
            body.put("start_cursor", cursor);
        }
        if (filter != null && !filter.isNull()) {
            body.set("filter", filter);
        }
        return post("/v1/data_sources/" + id(dataSourceId) + "/query", body);
    }

    /**
     * 검색 — {@code last_edited_time} 내림차순. 델타 워터마크용이며 <b>완전한 인벤토리가 아니다</b>
     * (노션 search-optimizations-and-limitations) — 계층 순회·data source 질의와 함께 쓴다.
     *
     * @param objectType {@code page} 또는 {@code data_source}(2025-09-03부터 {@code database}가 아니다)
     */
    public JsonNode search(String cursor, String objectType) {
        if (!"page".equals(objectType) && !"data_source".equals(objectType)) {
            throw new IllegalArgumentException("objectType must be page or data_source");
        }
        ObjectNode body = objectMapper.createObjectNode();
        body.put("page_size", PAGE_SIZE);
        body.putObject("filter").put("property", "object").put("value", objectType);
        body.putObject("sort").put("timestamp", "last_edited_time").put("direction", "descending");
        if (cursor != null) {
            body.put("start_cursor", cursor);
        }
        return post("/v1/search", body);
    }

    /* ── 전송 ─────────────────────────────────────────────── */

    private JsonNode get(String path) {
        return send(path, null);
    }

    private JsonNode post(String path, JsonNode body) {
        return send(path, body);
    }

    private JsonNode send(String path, JsonNode body) {
        URI uri = resolve(path);
        String shape = shape(path);
        int attempt = 0;
        while (true) {
            attempt++;
            try {
                budget.acquire();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new NotionApiException(NotionApiException.Kind.UNAVAILABLE, 0, null, null,
                        "interrupted before " + shape, exception);
            }
            HttpResponse<String> response;
            try {
                HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                        .timeout(settings.requestTimeout())
                        .header("Authorization", "Bearer " + settings.token())
                        .header("Notion-Version", settings.notionVersion())
                        .header("Accept", "application/json");
                if (body == null) {
                    request.GET();
                } else {
                    request.header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
                }
                response = http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (HttpTimeoutException exception) {
                retryOrThrow(attempt, null, NotionApiException.Kind.UNAVAILABLE, 0, "timeout " + shape, exception);
                continue;
            } catch (IOException exception) {
                retryOrThrow(attempt, null, NotionApiException.Kind.UNAVAILABLE, 0, "io " + shape, exception);
                continue;
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new NotionApiException(NotionApiException.Kind.UNAVAILABLE, 0, null, null,
                        "interrupted " + shape, exception);
            }

            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                budget.onSuccess();
                try {
                    return objectMapper.readTree(response.body());
                } catch (IOException exception) {
                    throw new NotionApiException(NotionApiException.Kind.REJECTED, status, null, null,
                            "unparseable response " + shape, exception);
                }
            }
            JsonNode error = parseQuietly(response.body());
            String code = error.path("code").asText(null);
            // 503도 속도 제한과 같게 다룬다 — 엔진 계약(CLAUDE.md: 429·503은 시도 횟수 없이 미룬다).
            if (status == 429 || status == 529 || status == 503) {
                if ("public_api_request_blocked".equals(error.path("additional_data").path("rate_limit_reason").asText(""))) {
                    throw new NotionApiException(NotionApiException.Kind.BLOCKED, status, code, null,
                            "blocked " + shape, null);
                }
                Duration retryAfter = retryAfter(response, error).orElse(backoff(attempt));
                budget.onThrottled(retryAfter);
                if (attempt > settings.maxInPlaceRetries() || retryAfter.compareTo(settings.maxRetryAfter()) > 0) {
                    throw new NotionApiException(NotionApiException.Kind.THROTTLED, status, code, retryAfter,
                            "throttled " + status + " " + shape, null);
                }
                sleep(retryAfter);
                continue;
            }
            if (status == 500 || status == 502 || status == 504 || status == 409) {
                retryOrThrow(attempt, null, NotionApiException.Kind.UNAVAILABLE, status,
                        "status " + status + " " + shape, null);
                continue;
            }
            NotionApiException.Kind kind = switch (status) {
                case 404 -> NotionApiException.Kind.NOT_FOUND;
                case 401, 403 -> NotionApiException.Kind.UNAUTHORIZED;
                default -> status >= 500 ? NotionApiException.Kind.UNAVAILABLE : NotionApiException.Kind.REJECTED;
            };
            throw new NotionApiException(kind, status, code, null, "status " + status + " " + shape, null);
        }
    }

    private void retryOrThrow(int attempt, Duration wait, NotionApiException.Kind kind, int status, String message,
                              Throwable cause) {
        if (attempt > settings.maxInPlaceRetries()) {
            throw new NotionApiException(kind, status, null, null, message, cause);
        }
        sleep(wait == null ? backoff(attempt) : wait);
    }

    /** full jitter: [0, min(cap, base·2^n)). 노드가 동시에 깨어나 다시 429를 맞지 않게. */
    private Duration backoff(int attempt) {
        long ceiling = Math.min(BACKOFF_CAP.toMillis(), BACKOFF_BASE.toMillis() << Math.min(attempt - 1, 10));
        return Duration.ofMillis(ThreadLocalRandom.current().nextLong(Math.max(ceiling, 1)));
    }

    private void sleep(Duration duration) {
        try {
            sleeper.sleep(duration);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new NotionApiException(NotionApiException.Kind.UNAVAILABLE, 0, null, null, "interrupted", exception);
        }
    }

    /** {@code Retry-After}는 정수 초(노션 request-limits). 본문 {@code additional_data.retry_after}도 본다. */
    static Optional<Duration> retryAfter(HttpResponse<?> response, JsonNode error) {
        Optional<String> header = response.headers().firstValue("Retry-After");
        String raw = header.orElse(error.path("additional_data").path("retry_after").asText(null));
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            long seconds = Long.parseLong(raw.trim());
            return seconds < 0 ? Optional.empty() : Optional.of(Duration.ofSeconds(seconds));
        } catch (NumberFormatException exception) {
            return Optional.empty();
        }
    }

    private JsonNode parseQuietly(String body) {
        try {
            JsonNode node = body == null || body.isBlank() ? null : objectMapper.readTree(body);
            return node == null ? objectMapper.createObjectNode() : node;
        } catch (IOException exception) {
            return objectMapper.createObjectNode();
        }
    }

    private URI resolve(String path) {
        String base = settings.baseUrl().toString().replaceAll("/+$", "");
        return URI.create(base + path);
    }

    /** 경로 id는 UUID로 검증해 정본화한다 — 응답 값을 경로에 그대로 꽂지 않는다. */
    public static String id(String value) {
        return NotionExportIds.canonical(value)
                .orElseThrow(() -> new IllegalArgumentException("not a notion id"));
    }

    /**
     * 속성 id는 노션이 이미 퍼센트 인코딩해 준 짧은 문자열이다(예: {@code %3AUPp}) — 다시 인코딩하지 않고
     * 그대로 쓰되, 경로를 바꿀 수 있는 글자가 없는지만 본다.
     */
    static String propertyId(String value) {
        if (value == null || !value.matches("[A-Za-z0-9%._~-]{1,128}")) {
            throw new IllegalArgumentException("not a notion property id");
        }
        return value;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** 로그·예외용 경로 모양 — id·커서를 지운다. */
    private static String shape(String path) {
        int query = path.indexOf('?');
        String bare = query < 0 ? path : path.substring(0, query);
        return bare.replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "{id}");
    }

    /** 대기를 갈아 끼우는 훅(테스트). */
    @FunctionalInterface
    public interface Sleeper {
        Sleeper SYSTEM = duration -> Thread.sleep(duration.toMillis());

        void sleep(Duration duration) throws InterruptedException;
    }
}
