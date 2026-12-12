package com.platform.migrationservice.jira;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.migration.ratelimit.RetryAfter;
import com.platform.migrationservice.migration.ratelimit.SourceRateLimiter;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 원본 Jira REST 호출. 지키는 것은 컨플루언스 DC 클라이언트와 같다.
 *
 * <ul>
 *   <li>주소는 관리자가 적은 baseUrl + 우리가 만든 고정 경로뿐이다. 응답의 self·content 주소도 리다이렉트도 따라가지
 *       않는다 — 자격증명이 다른 호스트로 나갈 길이 없다.</li>
 *   <li>예외에는 코드만 싣는다. 응답 본문·주소·토큰은 싣지 않는다.</li>
 *   <li>429·503은 원본 전체를 쉬게 하고 시도 횟수를 쓰지 않는다.</li>
 * </ul>
 */
@Component
public class JiraClient {

    /** 점검에 필요한 필드만 받는다. security가 있으면 보안 수준이 걸린 이슈다. */
    private static final String SCAN_FIELDS = "summary,status,issuetype,priority,resolution,assignee,reporter,security,"
            + "updated,attachment,comment,issuelinks,worklog";

    /** 워커가 우리 쪽 속도 예산을 그 자리에서 기다리는 상한. 점유는 하트비트가 늘린다. */
    private static final Duration BACKGROUND_WAIT = Duration.ofMinutes(5);

    private final ObjectMapper json;
    private final JiraImportProperties properties;
    private final SourceRateLimiter limiter;
    private final HttpClient http;

    public JiraClient(ObjectMapper json, JiraImportProperties properties, SourceRateLimiter limiter) {
        this.json = json;
        this.properties = properties;
        this.limiter = limiter;
        this.http = HttpClient.newBuilder().connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** next가 null이면 끝. */
    record SearchPage(List<JsonNode> issues, String next) {
    }

    record Paged(List<JsonNode> items, int total, boolean last) {
    }

    /** 토큰 주인. 익명으로 통과한 응답을 성공으로 보지 않으려고 점검에서 먼저 부른다. */
    JsonNode myself(JiraCredentials c) {
        return get(c, "/myself");
    }

    JsonNode project(JiraCredentials c, String key) {
        return get(c, "/project/" + encode(key));
    }

    /** 고를 수 있는 프로젝트(최대 200개). */
    List<JsonNode> projects(JiraCredentials c) {
        List<JsonNode> found = new ArrayList<>();
        if (c.kind() == JiraKind.DC) {
            getAny(c, "/project").forEach(found::add);
            return found.size() > 200 ? List.copyOf(found.subList(0, 200)) : found;
        }
        for (int start = 0; start < 200; start += 50) {
            JsonNode page = get(c, "/project/search?orderBy=key&maxResults=50&startAt=" + start);
            page.path("values").forEach(found::add);
            if (page.path("isLast").asBoolean(true) || page.path("values").isEmpty()) {
                break;
            }
        }
        return found;
    }

    /** 이 계정에 보이는 이슈 수. 클라우드는 어림수다. */
    Long count(JiraCredentials c, String jql) {
        JsonNode count;
        if (c.kind() == JiraKind.DC) {
            count = get(c, "/search?maxResults=0&fields=id&jql=" + encode(jql)).path("total");
        } else {
            String body = json.createObjectNode().put("jql", jql).toString();
            count = read(send(c, request(c, "/search/approximate-count").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build())).path("count");
        }
        return count.isIntegralNumber() ? count.asLong() : null;
    }

    /** cursor는 클라우드면 nextPageToken, DC면 startAt이다. */
    SearchPage search(JiraCredentials c, String jql, String cursor, int size) {
        String common = "maxResults=" + size + "&fields=" + SCAN_FIELDS + "&jql=" + encode(jql);
        if (c.kind() == JiraKind.CLOUD) {
            JsonNode page = get(c, "/search/jql?" + common + (cursor == null ? "" : "&nextPageToken=" + encode(cursor)));
            return new SearchPage(array(page, "issues"),
                    page.path("isLast").asBoolean(false) ? null : text(page, "nextPageToken"));
        }
        int start = cursor == null ? 0 : Integer.parseInt(cursor);
        JsonNode page = get(c, "/search?" + common + "&startAt=" + start);
        List<JsonNode> issues = array(page, "issues");
        // 서버가 maxResults를 줄여 줄 수 있다 — 요청한 수가 아니라 받은 수만큼 나아간다
        int after = start + issues.size();
        boolean last = issues.isEmpty() || after >= page.path("total").asLong(0);
        return new SearchPage(issues, last ? null : String.valueOf(after));
    }

    JsonNode issue(JiraCredentials c, String id) {
        return get(c, "/issue/" + encode(id) + "?expand=renderedFields,names,schema");
    }

    /** 검색·이슈 응답에 딸려 오는 댓글은 일부일 수 있어 전용 주소로 끝까지 읽는다. */
    Paged comments(JiraCredentials c, String issueId, int start) {
        return paged(get(c, "/issue/" + encode(issueId) + "/comment?startAt=" + start
                + "&maxResults=50&orderBy=created&expand=renderedBody,properties"), "comments", start);
    }

    /** DC는 나누지 않고 한 번에 준다(startAt을 무시한다). */
    Paged worklogs(JiraCredentials c, String issueId, int start) {
        return paged(get(c, "/issue/" + encode(issueId) + "/worklog?startAt=" + start + "&maxResults=100"),
                "worklogs", start);
    }

    List<JsonNode> watchers(JiraCredentials c, String issueId) {
        return array(get(c, "/issue/" + encode(issueId) + "/watchers"), "watchers");
    }

    /**
     * 첨부 본체. 클라우드는 공식 매개변수 {@code redirect=false}로 미디어 저장소 리다이렉트 없이 같은 호스트에서 받고,
     * DC는 응답의 content 주소 대신 같은 모양의 고정 경로를 우리가 만든다. 호출자가 스트림을 닫는다.
     */
    InputStream attachment(JiraCredentials c, String id, String filename) {
        String path = c.kind() == JiraKind.CLOUD
                ? c.kind().api + "/attachment/content/" + encode(id) + "?redirect=false"
                : "/secure/attachment/" + encode(id) + "/" + encode(filename);
        return send(c, HttpRequest.newBuilder().uri(URI.create(c.baseUrl() + path))
                .timeout(properties.readTimeout()).header("Authorization", c.authorization()).GET().build()).body();
    }

    private static Paged paged(JsonNode page, String name, int start) {
        List<JsonNode> items = array(page, name);
        int total = page.path("total").asInt(start + items.size());
        return new Paged(items, total, items.isEmpty() || start + items.size() >= total);
    }

    private static List<JsonNode> array(JsonNode page, String name) {
        JsonNode array = page.path(name);
        if (!array.isArray()) {
            throw MigrationStageException.permanent(JiraCodes.INVALID_RESPONSE);
        }
        List<JsonNode> items = new ArrayList<>(array.size());
        array.forEach(items::add);
        return items;
    }

    private JsonNode get(JiraCredentials c, String path) {
        JsonNode body = getAny(c, path);
        if (!body.isObject()) {
            throw MigrationStageException.permanent(JiraCodes.INVALID_RESPONSE);
        }
        return body;
    }

    private JsonNode getAny(JiraCredentials c, String path) {
        return read(send(c, request(c, path).GET().build()));
    }

    private HttpRequest.Builder request(JiraCredentials c, String path) {
        return HttpRequest.newBuilder().uri(URI.create(c.baseUrl() + c.kind().api + path))
                .timeout(properties.readTimeout()).header("Authorization", c.authorization())
                .header("Accept", "application/json").header("X-Atlassian-Token", "no-check");
    }

    private JsonNode read(HttpResponse<InputStream> response) {
        byte[] bytes;
        InputStream in = response.body();
        // 요청 제한 시간은 머리말까지만 잰다 — 본문이 멎거나 한 글자씩 흘러도 여기서 끊는다
        CompletableFuture<Void> deadline = new CompletableFuture<Void>()
                .orTimeout(properties.readTimeout().toMillis(), TimeUnit.MILLISECONDS);
        deadline.whenComplete((done, late) -> {
            if (late != null) {
                close(in);
            }
        });
        try (in) {
            bytes = in.readNBytes(JiraImportProperties.MAX_JSON_BYTES + 1);
        } catch (IOException e) {
            throw MigrationStageException.retryable(JiraCodes.UNAVAILABLE);
        } finally {
            deadline.complete(null);
        }
        if (deadline.isCompletedExceptionally()) {
            throw MigrationStageException.retryable(JiraCodes.UNAVAILABLE); // 끊긴 자리까지만 읽힌 본문이다
        }
        if (bytes.length > JiraImportProperties.MAX_JSON_BYTES) {
            throw MigrationStageException.permanent(JiraCodes.RESPONSE_TOO_LARGE);
        }
        try {
            JsonNode node = json.readTree(bytes);
            if (node != null && node.isContainerNode()) {
                return node;
            }
        } catch (IOException e) {
            // 아래에서 같은 코드로 올린다 — 파서 문구에는 원본 본문 조각이 들어 있다
        }
        throw MigrationStageException.permanent(JiraCodes.INVALID_RESPONSE);
    }

    private HttpResponse<InputStream> send(JiraCredentials c, HttpRequest request) {
        String ref = c.sourceRef();
        if (c.background()) {
            limiter.acquireWithin(ref, properties.rateLimit(), JiraCodes.THROTTLED, BACKGROUND_WAIT);
        } else {
            limiter.acquire(ref, properties.rateLimit(), JiraCodes.THROTTLED);
        }
        long started = System.nanoTime();
        HttpResponse<InputStream> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            // 원인 문구에 주소가 붙을 수 있어 싣지 않는다
            throw MigrationStageException.throttled(JiraCodes.UNAVAILABLE,
                    limiter.onThrottled(ref, properties.rateLimit(), null, 0));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw MigrationStageException.retryable(JiraCodes.UNAVAILABLE);
        }
        int status = response.statusCode();
        if (status == 200) {
            limiter.onSuccess(ref, properties.rateLimit(), Duration.ofNanos(System.nanoTime() - started));
            return response;
        }
        close(response.body());
        if (status == 429 || status == 503) {
            Duration wait = RetryAfter.parse(response.headers().firstValue("Retry-After"), Instant.now());
            throw MigrationStageException.throttled(JiraCodes.THROTTLED,
                    limiter.onThrottled(ref, properties.rateLimit(), wait, status));
        }
        if (status >= 500) {
            throw MigrationStageException.retryable(JiraCodes.UNAVAILABLE);
        }
        throw MigrationStageException.permanent(status >= 300 && status < 400 ? JiraCodes.REDIRECT_REFUSED
                : status == 401 ? JiraCodes.AUTH
                : status == 403 ? JiraCodes.FORBIDDEN
                : status == 404 ? JiraCodes.NOT_FOUND
                : JiraCodes.BAD_REQUEST);
    }

    private static void close(InputStream body) {
        try {
            body.close();
        } catch (IOException ignored) {
            // 버리는 본문이다
        }
    }

    static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isValueNode() && !value.isNull() && !value.asText().isBlank() ? value.asText() : null;
    }

    /** 경로·쿼리 양쪽에 쓰려고 공백을 %20으로 둔다(+는 경로에서 글자 그대로다). */
    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
