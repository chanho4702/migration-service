package com.platform.migrationservice.wiki;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.ratelimit.RetryAfter;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 위키 첨부 업로드 계약(E-2.1~E-2.3)의 클라이언트 — raw 단일 요청, 업로드 세션, 파트 전송(proxy·presigned), complete.
 *
 * <p>규칙:
 * <ul>
 *   <li>본문은 언제나 스트림이다({@code BodyPublishers.ofInputStream}, 길이는 {@code fixedLength}) — 힙에 올리지 않는다.</li>
 *   <li>proxy 대상은 위키 상대경로이고 접두({@code /internal/wiki/import/uploads/})를 검사한 뒤 내부 토큰·행위자·
 *       파트 sha256을 붙인다. presigned 대상은 저장소 절대 URL이고 {@code presignOrigin}으로 시작해야 하며
 *       <b>위키 비밀을 붙이지 않는다</b>(저장소에 내부 토큰을 흘리지 않는다).</li>
 *   <li>상태 코드: 409 = {@link #CONFLICT}(세션 조회 후 판단), 422 = {@link #INTEGRITY}(재시도 가능), 413 =
 *       {@link #TOO_LARGE}(비재시도), 429 = THROTTLED, 5xx·연결 실패 = 재시도 가능.</li>
 * </ul>
 */
@Component
@Slf4j
public class WikiUploadClient {

    /** 멱등 키가 헤더 규칙을 어겼다(엔진 버그 방어선 — 정상 경로는 ImportKeys가 접는다). */
    public static final String INVALID_IMPORT_KEY = "WIKI_IMPORT_KEY_INVALID";

    public static final String CONFLICT = "WIKI_UPLOAD_CONFLICT";
    public static final String INTEGRITY = "WIKI_IMPORT_INTEGRITY";
    public static final String TOO_LARGE = "WIKI_IMPORT_TOO_LARGE";
    /** presigned 대상에 닿지 못했다(연결 실패) — 그 파트만 proxy로 강등한다. */
    public static final String STORAGE_UNREACHABLE = "WIKI_STORAGE_UNREACHABLE";
    /** presigned URL이 만료됐거나 서명이 거부됐다(403) — 대상을 다시 받는다. */
    public static final String STORAGE_SIGNATURE = "WIKI_STORAGE_SIGNATURE";

    static final String UPLOADS_PREFIX = WikiImportProperties.IMPORT_PATH + "/uploads/";
    private static final long INFO_TTL_NANOS = Duration.ofSeconds(60).toNanos();

    private final WikiImportProperties properties;
    private final ObjectMapper json;
    private final HttpClient http;
    private volatile Info cachedInfo;
    private volatile long cachedAt;

    /** presigned 대상이 허용 목록에 있는가 — 엔진이 세션 모드를 고를 때. */
    public boolean presignAllowed(String url) {
        return properties.presignAllowed(url);
    }

    public WikiUploadClient(WikiImportProperties properties, ObjectMapper json) {
        this.properties = properties;
        this.json = json;
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(properties.connectTimeout())
                .build();
    }

    // -- 저장소 정보 ---------------------------------------------------

    /**
     * E-2.1. 위키가 아직 이 계약을 모르면(404) {@link Info#legacy()} — 엔진은 예전 multipart 경로를 쓴다.
     * 1분 캐시한다.
     */
    public Info info(long actorId) {
        Info cached = cachedInfo;
        if (cached != null && System.nanoTime() - cachedAt < INFO_TTL_NANOS) {
            return cached;
        }
        HttpResponse<String> response = sendString(request("/storage-info", actorId, null).GET().build());
        Info info;
        if (response.statusCode() == 404) {
            info = Info.legacyInfo();
        } else {
            check(response);
            JsonNode n = parse(response.body());
            List<String> modes = new ArrayList<>();
            n.path("uploadModes").forEach(m -> modes.add(m.asText()));
            info = new Info(false, n.path("writeBackend").asText("UNKNOWN"), n.path("emulator").asBoolean(false),
                    modes, n.path("defaultUploadMode").asText("proxy"), text(n, "presignOrigin"),
                    n.path("maxAttachmentBytes").asLong(53_687_091_200L), n.path("rawMaxBytes").asLong(16_777_216L),
                    n.path("partSizeBytes").asLong(16_777_216L), n.path("maxParts").asInt(10_000),
                    n.hasNonNull("revisionKeepCount") ? n.get("revisionKeepCount").asInt() : null,
                    n.hasNonNull("usableBytes") ? n.get("usableBytes").asLong() : null);
        }
        cachedInfo = info;
        cachedAt = System.nanoTime();
        return info;
    }

    /** 테스트가 저장소 정보 캐시를 비운다. */
    public void forgetInfo() {
        cachedInfo = null;
    }

    // -- raw ----------------------------------------------------------

    /** E-2.2. 16MiB 이하 소형 첨부 한 요청. */
    public Attachment uploadRaw(long actorId, long pageId, String importKey, String filename, long size,
                                String sha256, boolean deferIndexing, Supplier<InputStream> body) {
        HttpRequest.Builder builder = request("/pages/" + pageId + "/attachments/raw", actorId, importKey)
                .header("Content-Type", "application/octet-stream")
                .header("X-Content-Sha256", sha256)
                .header("X-Filename", filenameHeader(filename))
                .PUT(HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofInputStream(body), size));
        deferIndexing(builder, deferIndexing);
        HttpResponse<String> response = sendString(builder.build());
        check(response);
        return attachment(parse(response.body()));
    }

    // -- 세션 ---------------------------------------------------------

    /** E-2.3 POST /uploads. 같은 키·같은 크기·sha의 열린 세션이 있으면 그 세션(재개)이 온다. */
    public Session begin(long actorId, String importKey, long pageId, String filename, String contentType,
                         long size, String sha256, String uploadMode, boolean deferIndexing) {
        ObjectNode body = json.createObjectNode();
        body.put("pageId", pageId);
        body.put("filename", filename);
        if (contentType == null) {
            body.putNull("contentType");
        } else {
            body.put("contentType", contentType);
        }
        body.put("sizeBytes", size);
        body.put("sha256", sha256);
        body.putNull("partSizeBytes");
        if (uploadMode == null) {
            body.putNull("uploadMode");
        } else {
            body.put("uploadMode", uploadMode);
        }
        HttpRequest.Builder builder = request("/uploads", actorId, importKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
        deferIndexing(builder, deferIndexing);
        HttpResponse<String> response = sendString(builder.build());
        check(response);
        return session(parse(response.body()));
    }

    public Session get(long actorId, String uploadId) {
        HttpResponse<String> response = sendString(request("/uploads/" + encode(uploadId), actorId, null).GET().build());
        check(response);
        return session(parse(response.body()));
    }

    /** 지정 파트의 대상(presigned 만료 재발급·proxy 강등). */
    public List<Target> targets(long actorId, String uploadId, List<Integer> numbers, boolean proxy) {
        StringBuilder query = new StringBuilder("?numbers=");
        for (int i = 0; i < numbers.size(); i++) {
            query.append(i == 0 ? "" : ",").append(numbers.get(i));
        }
        if (proxy) {
            query.append("&mode=proxy");
        }
        HttpResponse<String> response = sendString(
                request("/uploads/" + encode(uploadId) + "/parts" + query, actorId, null).GET().build());
        check(response);
        return targetList(parse(response.body()).path("targets"));
    }

    /**
     * 파트 하나를 보낸다. proxy면 위키로(토큰·행위자·파트 sha256), presigned면 저장소로(서명 헤더만).
     *
     * @return 저장소/위키가 준 ETag(presigned면 정본, proxy면 위키 응답의 etag — 없을 수 있다)
     */
    public PartAck putPart(long actorId, Target target, long length, String partSha256, String presignOrigin,
                           Supplier<InputStream> body) {
        if (target.proxy()) {
            if (!target.url().startsWith(UPLOADS_PREFIX)) {
                throw MigrationStageException.permanent(WikiImportCodes.REJECTED);
            }
            HttpRequest.Builder builder = HttpRequest.newBuilder(absolute(target.url()))
                    .timeout(partTimeout(length))
                    .header("X-Actor-Id", String.valueOf(actorId))
                    .header("X-Part-Sha256", partSha256);
            if (!properties.internalToken().isBlank()) {
                builder.header("X-Internal-Token", properties.internalToken());
            }
            target.headers().forEach(builder::header);
            builder.method(target.method(),
                    HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofInputStream(body), length));
            HttpResponse<String> response = sendString(builder.build());
            check(response);
            JsonNode n = parse(response.body());
            return new PartAck(target.partNumber(), text(n, "etag"), n.path("receivedBytes").asLong(0));
        }
        if (!properties.presignAllowed(target.url())) {
            // 운영자가 허용한 저장소 origin 밖의 주소는 따라가지 않는다(SSRF 허용 목록, 63 P1).
            throw MigrationStageException.permanent(WikiImportCodes.REJECTED);
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(target.url())).timeout(partTimeout(length));
        target.headers().forEach(builder::header);
        builder.method(target.method(),
                HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofInputStream(body), length));
        HttpResponse<String> response;
        try {
            response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw MigrationStageException.retryable(STORAGE_UNREACHABLE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw MigrationStageException.retryable(WikiImportCodes.UNAVAILABLE);
        }
        int status = response.statusCode();
        if (status == 403) {
            throw MigrationStageException.retryable(STORAGE_SIGNATURE);
        }
        if (status == 429 || status == 503) {
            throw MigrationStageException.throttled(WikiImportCodes.THROTTLED,
                    RetryAfter.parse(response.headers().firstValue("Retry-After"), Instant.now()));
        }
        if (status >= 500) {
            throw MigrationStageException.retryable(WikiImportCodes.UNAVAILABLE);
        }
        if (status >= 300) {
            throw MigrationStageException.permanent(WikiImportCodes.REJECTED);
        }
        return new PartAck(target.partNumber(), response.headers().firstValue("ETag").orElse(null), 0);
    }

    /** E-2.3 complete. 200 COMPLETED 또는 202 VERIFYING(세션 상태로 돌려준다). */
    public Session complete(long actorId, String uploadId, List<CompletedPart> parts) {
        ObjectNode body = json.createObjectNode();
        ArrayNode array = body.putArray("parts");
        for (CompletedPart part : parts) {
            ObjectNode node = array.addObject();
            node.put("partNumber", part.partNumber());
            if (part.sha256() == null) {
                node.putNull("sha256");
            } else {
                node.put("sha256", part.sha256());
            }
            if (part.etag() == null) {
                node.putNull("etag");
            } else {
                node.put("etag", part.etag());
            }
        }
        HttpResponse<String> response = sendString(request("/uploads/" + encode(uploadId) + "/complete", actorId, null)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build());
        check(response);
        return session(parse(response.body()));
    }

    // -- 응답 모양 ------------------------------------------------------

    /**
     * @param legacy 위키가 E-2.1~2.3을 모른다(옛 위키) — multipart 경로만 쓸 수 있다
     */
    public record Info(boolean legacy, String writeBackend, boolean emulator, List<String> uploadModes,
                       String defaultUploadMode, String presignOrigin, long maxAttachmentBytes, long rawMaxBytes,
                       long partSizeBytes, int maxParts, Integer revisionKeepCount, Long usableBytes) {

        static Info legacyInfo() {
            return new Info(true, "UNKNOWN", false, List.of(), "proxy", null, 53_687_091_200L, 16_777_216L,
                    16_777_216L, 10_000, null, null);
        }
    }

    public record Attachment(long attachmentId, String inlineUrl, String downloadUrl, String outcome, Long sizeBytes,
                             String sha256) {
    }

    public record Target(int partNumber, String method, String url, Map<String, String> headers, Instant expiresAt) {
        public boolean proxy() {
            return url.startsWith("/");
        }
    }

    public record Session(String uploadId, long pageId, long sizeBytes, String sha256, long partSizeBytes,
                          int partCount, String mode, String status, List<Integer> receivedParts, long receivedBytes,
                          List<Target> targets, Attachment attachment, String failure) {

        public boolean gone() {
            return "FAILED".equals(status) && failure != null && failure.contains("UPLOAD_GONE");
        }
    }

    public record PartAck(int partNumber, String etag, long receivedBytes) {
    }

    public record CompletedPart(int partNumber, String sha256, String etag) {
    }

    // -- 내부 -----------------------------------------------------------

    private HttpRequest.Builder request(String path, long actorId, String importKey) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(properties.resolve(path))
                .timeout(properties.requestTimeout())
                .header("X-Actor-Id", String.valueOf(actorId))
                .header("Accept", "application/json");
        if (!properties.internalToken().isBlank()) {
            builder.header("X-Internal-Token", properties.internalToken());
        }
        if (importKey != null) {
            // 헤더 규칙(출력 가능한 ASCII·200자, E-2.0)을 어긴 키는 HttpClient가 IllegalArgumentException을 던진다 —
            // 그대로 두면 "예상 못 한 실패"로 재시도를 태운다. 다시 해도 같으므로 이 첨부만 비재시도로 끝낸다.
            if (!com.platform.migrationservice.migration.ImportKeys.valid(importKey)) {
                throw com.platform.migrationservice.migration.worker.MigrationStageException.permanent(INVALID_IMPORT_KEY);
            }
            builder.header("X-Import-Key", importKey);
        }
        return builder;
    }

    private static void deferIndexing(HttpRequest.Builder builder, boolean defer) {
        if (defer || ImportRequestContext.deferIndexing()) {
            builder.header("X-Import-Defer-Indexing", "true");
        }
    }

    /** 파트 하나에 넉넉한 시간 — 최소 요청 타임아웃, 대략 2MB/s 이상이면 끝나는 길이. */
    private Duration partTimeout(long length) {
        Duration byLength = Duration.ofSeconds(30 + length / (2L * 1024 * 1024));
        return byLength.compareTo(properties.requestTimeout()) > 0 ? byLength : properties.requestTimeout();
    }

    private URI absolute(String relative) {
        String base = properties.baseUri().toString();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return URI.create(base + relative);
    }

    private HttpResponse<String> sendString(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException exception) {
            if (exception.getCause() instanceof UncheckedIOException || exception instanceof java.net.http.HttpTimeoutException) {
                log.warn("위키 업로드 요청 실패: {} {}", request.method(), request.uri().getPath());
            }
            throw MigrationStageException.retryable(WikiImportCodes.UNAVAILABLE);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw MigrationStageException.retryable(WikiImportCodes.UNAVAILABLE);
        }
    }

    private void check(HttpResponse<String> response) {
        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            return;
        }
        String path = response.uri().getPath();
        String error = errorOf(response.body());
        switch (status) {
            case 429 -> throw MigrationStageException.throttled(WikiImportCodes.THROTTLED,
                    RetryAfter.parse(response.headers().firstValue("Retry-After"), Instant.now()));
            case 409 -> {
                log.warn("위키 업로드 상태 충돌: path={} error={}", path, error);
                throw new MigrationStageException(CONFLICT, MigrationStageException.Kind.RETRYABLE, null, null);
            }
            case 422 -> {
                log.warn("위키 업로드 무결성 불일치: path={} error={}", path, error);
                throw MigrationStageException.retryable(INTEGRITY);
            }
            case 413 -> throw MigrationStageException.permanent(TOO_LARGE);
            case 404 -> throw MigrationStageException.permanent(WikiImportCodes.NOT_FOUND);
            default -> {
                if (status >= 500) {
                    log.error("위키 업로드 실패(재시도): status={} path={} error={}", status, path, error);
                    throw MigrationStageException.retryable(WikiImportCodes.UNAVAILABLE);
                }
                log.error("위키 업로드 거부: status={} path={} error={}", status, path, error);
                throw MigrationStageException.permanent(WikiImportCodes.REJECTED);
            }
        }
    }

    private Session session(JsonNode n) {
        List<Integer> received = new ArrayList<>();
        n.path("receivedParts").forEach(p -> received.add(p.asInt()));
        JsonNode attachment = n.get("attachment");
        return new Session(text(n, "uploadId"), n.path("pageId").asLong(), n.path("sizeBytes").asLong(),
                text(n, "sha256"), n.path("partSizeBytes").asLong(), n.path("partCount").asInt(),
                text(n, "mode"), text(n, "status"), received, n.path("receivedBytes").asLong(),
                targetList(n.path("targets")),
                attachment == null || attachment.isNull() ? null : attachment(attachment), text(n, "failure"));
    }

    private List<Target> targetList(JsonNode array) {
        List<Target> targets = new ArrayList<>();
        for (JsonNode t : array) {
            Map<String, String> headers = new LinkedHashMap<>();
            t.path("headers").fields().forEachRemaining(e -> headers.put(e.getKey(), e.getValue().asText()));
            String expires = text(t, "expiresAt");
            targets.add(new Target(t.path("partNumber").asInt(), t.path("method").asText("PUT"), t.path("url").asText(),
                    headers, expires == null ? null : Instant.parse(expires)));
        }
        return targets;
    }

    private static Attachment attachment(JsonNode n) {
        return new Attachment(n.path("attachmentId").asLong(), text(n, "inlineUrl"), text(n, "downloadUrl"),
                text(n, "outcome"), n.hasNonNull("sizeBytes") ? n.get("sizeBytes").asLong() : null, text(n, "sha256"));
    }

    private JsonNode parse(String body) {
        try {
            return json.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (IOException exception) {
            throw MigrationStageException.permanent(WikiImportCodes.REJECTED);
        }
    }

    private String errorOf(String body) {
        try {
            return body == null || body.isBlank() ? "" : json.readTree(body).path("error").asText("");
        } catch (IOException e) {
            return "";
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** ASCII면 그대로, 아니면 RFC 5987(E-2.2). */
    static String filenameHeader(String filename) {
        boolean ascii = filename.chars().allMatch(c -> c >= 0x20 && c < 0x7f);
        if (ascii) {
            return filename;
        }
        return "UTF-8''" + URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
