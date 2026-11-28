package com.platform.migrationservice.wiki;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 위키 내부 import API를 부르는 JDK HttpClient 구현.
 *
 * 세 가지가 이 클래스의 규칙이다.
 *
 * 1. **주소를 조립하는 곳은 여기뿐이다.** 원본 응답이 알려 준 URL을 따라가지 않고 고정 패턴으로만
 *    만든다 — 이관 엔진 전체에 걸린 SSRF 규칙을 위키 호출에도 그대로 적용한다.
 * 2. **토큰은 로그에 남기지 않는다.** 실패 로그에 싣는 것은 상태 코드와 경로뿐이다.
 * 3. **실패를 삼키지 않는다.** 닿지 못했으면 재시도 가능한 단계 실패로, 거부당했으면 비재시도
 *    실패로 올린다. "못 옮겼다"를 조용한 성공으로 만들면 문서가 빠진 잡이 COMPLETED로 끝난다.
 */
@Component
@Slf4j
public class WikiImportClient implements WikiImportApi {

    private static final String INTERNAL_TOKEN_HEADER = "X-Internal-Token";
    private static final String ACTOR_HEADER = "X-Actor-Id";

    private final WikiImportProperties properties;
    private final ObjectMapper json;
    private final HttpClient http;

    public WikiImportClient(WikiImportProperties properties, ObjectMapper json) {
        this.properties = properties;
        this.json = json;
        this.http = HttpClient.newBuilder()
                // 위키가 리다이렉트로 다른 곳을 가리켜도 따라가지 않는다 — 내부 토큰이 붙은 요청이다.
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(properties.connectTimeout())
                .build();
    }

    @Override
    public PageWritten createPage(long actorId, NewPage page) {
        ObjectNode body = json.createObjectNode();
        body.put("spaceId", page.spaceId());
        putNullable(body, "parentId", page.parentId());
        body.put("type", page.type().json());
        body.put("title", page.title());
        body.put("content", page.content());
        body.put("createdAt", page.createdAt().toString());
        body.put("updatedAt", page.updatedAt().toString());
        putNullable(body, "authorId", page.authorId());
        putNullable(body, "importedAuthorName", page.importedAuthorName());
        putNullable(body, "sourceUrl", page.sourceUrl());
        putNullable(body, "sortOrder", page.sortOrder());
        body.set("labels", stringArray(page.labels()));
        putNullable(body, "importKey", page.importKey());
        putNullable(body, "historySlots", page.historySlots());
        if (!page.revisions().isEmpty()) {
            ArrayNode revisions = body.putArray("revisions");
            for (NewRevision revision : page.revisions()) {
                ObjectNode node = revisions.addObject();
                node.put("version", revision.version());
                putNullable(node, "title", revision.title());
                node.put("content", revision.content());
                putNullable(node, "editorId", revision.editorId());
                putNullable(node, "editorName", revision.editorName());
                putNullable(node, "savedAt", revision.savedAt() == null ? null
                        : revision.savedAt().toString());
                putNullable(node, "changeNote", revision.changeNote());
            }
        }
        return pageWritten(send(jsonRequest("/pages", actorId, "POST", body)));
    }

    @Override
    public PageWritten updatePage(long actorId, long pageId, PageUpdate update) {
        ObjectNode body = json.createObjectNode();
        body.put("title", update.title());
        body.put("content", update.content());
        body.put("updatedAt", update.updatedAt().toString());
        putNullable(body, "editorId", update.editorId());
        putNullable(body, "editorName", update.editorName());
        putNullable(body, "changeNote", update.changeNote());
        putNullable(body, "sourceUrl", update.sourceUrl());
        body.set("labels", stringArray(update.labels()));
        return pageWritten(send(jsonRequest("/pages/" + pageId, actorId, "PUT", body)));
    }

    /** 쓰기 응답에서 위키가 보고한 손실까지 꺼낸다 — 버리면 보고서에서 사라진다. */
    private PageWritten pageWritten(HttpResponse<String> response) {
        JsonNode node = parse(response.body());
        List<WriteIssue> issues = new ArrayList<>();
        for (JsonNode issue : node.path("issues")) {
            String code = issue.path("code").asText("");
            if (!code.isBlank()) {
                issues.add(new WriteIssue(issue.path("severity").asText("WARNING"), code));
            }
        }
        return new PageWritten(node.path("pageId").asLong(), node.path("version").asInt(1), issues,
                node.hasNonNull("outcome") ? node.get("outcome").asText() : null);
    }

    @Override
    public void replaceContent(long actorId, long pageId, String content) {
        ObjectNode body = json.createObjectNode();
        body.put("content", content);
        body.put("bumpVersion", false);
        send(jsonRequest("/pages/" + pageId + "/content", actorId, "PUT", body));
    }

    @Override
    public void rewriteContent(long actorId, long pageId, String content, String changeNote) {
        rewriteContent(actorId, pageId, content, changeNote, null);
    }

    @Override
    public void rewriteContent(long actorId, long pageId, String content, String changeNote, Integer expectedVersion) {
        ObjectNode body = json.createObjectNode();
        body.put("content", content);
        body.put("bumpVersion", true);
        body.put("changeNote", changeNote);
        putNullable(body, "expectedVersion", expectedVersion);
        send(jsonRequest("/pages/" + pageId + "/content", actorId, "PUT", body));
    }

    @Override
    public void reorder(long actorId, long pageId, long sortOrder) {
        ObjectNode body = json.createObjectNode();
        body.put("sortOrder", sortOrder);
        send(jsonRequest("/pages/" + pageId + "/order", actorId, "PUT", body));
    }

    @Override
    public String movePage(long actorId, long pageId, Long parentId, Integer position, Long expectedVersion) {
        ObjectNode body = json.createObjectNode();
        if (parentId == null) {
            body.putNull("parentId");
        } else {
            body.put("parentId", parentId);
        }
        if (position == null) {
            body.putNull("position");
        } else {
            body.put("position", position);
        }
        if (expectedVersion == null) {
            body.putNull("expectedVersion");
        } else {
            body.put("expectedVersion", expectedVersion);
        }
        return parse(send(jsonRequest("/pages/" + pageId + "/move", actorId, "POST", body)).body())
                .path("outcome").asText("MOVED");
    }

    /**
     * 파일을 multipart로 **스트리밍**해 올린다. 바이트를 다시 메모리에 담지 않는 이유는 상한이
     * 100MB이기 때문이다 — 한 번에 읽으면 워커가 파일 하나에 그만큼을 붙든다.
     *
     * 길이를 미리 알리지 않으므로(chunked) 위키 쪽 multipart 상한은 첨부 설정과 같아야 한다.
     */
    @Override
    public UploadedAttachment uploadAttachment(long actorId, long pageId, Path file, String filename,
                                               String contentType, String checksum,
                                               Integer sourceVersion) {
        String boundary = "----migration" + UUID.randomUUID().toString().replace("-", "");
        StringBuilder fields = new StringBuilder();
        appendField(fields, boundary, "filename", filename);
        appendField(fields, boundary, "contentType", contentType);
        appendField(fields, boundary, "checksum", checksum);
        if (sourceVersion != null) {
            appendField(fields, boundary, "sourceVersion", String.valueOf(sourceVersion));
        }
        // 파일명은 헤더에도 넣되 ASCII로 눕힌다 — 권위 있는 값은 위의 filename 필드다(한글 파일명).
        String header = fields
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + asciiName(filename) + "\"\r\n"
                + "Content-Type: " + contentType + "\r\n\r\n";
        byte[] preamble = header.getBytes(StandardCharsets.UTF_8);
        byte[] epilogue = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);

        HttpRequest request = baseRequest("/pages/" + pageId + "/attachments", actorId)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> streamOf(preamble, file, epilogue)))
                .build();
        JsonNode response = parse(send(request).body());
        return new UploadedAttachment(response.path("attachmentId").asLong(),
                response.path("inlineUrl").asText(null), response.path("downloadUrl").asText(null),
                outcomeOf(response.path("outcome").asText("")));
    }

    @Override
    public long createComment(long actorId, long pageId, NewComment comment) {
        ObjectNode body = json.createObjectNode();
        putNullable(body, "parentCommentId", comment.parentCommentId());
        putNullable(body, "authorId", comment.authorId());
        putNullable(body, "authorName", comment.authorName());
        body.put("body", comment.body());
        body.put("createdAt", (comment.createdAt() == null ? Instant.now() : comment.createdAt()).toString());
        JsonNode response = parse(
                send(jsonRequest("/pages/" + pageId + "/comments", actorId, "POST", body)).body());
        return response.path("commentId").asLong();
    }

    @Override
    public boolean commentExists(long actorId, long commentId) {
        HttpResponse<String> response = call(baseRequest("/comments/" + commentId, actorId)
                .GET().build());
        if (response.statusCode() == 404) {
            return false;
        }
        checkStatus(response);
        return true;
    }

    @Override
    public void replaceRestrictions(long actorId, long pageId, List<RestrictionPrincipal> view,
                                    List<RestrictionPrincipal> edit) {
        ObjectNode body = json.createObjectNode();
        body.set("view", principalArray(view));
        body.set("edit", principalArray(edit));
        send(jsonRequest("/pages/" + pageId + "/restrictions", actorId, "PUT", body));
    }

    @Override
    public Optional<ImportedPageView> getPage(long actorId, long pageId) {
        return getPage(actorId, pageId, true);
    }

    @Override
    public Optional<ImportedPageView> getPage(long actorId, long pageId, boolean includeAttachments) {
        HttpResponse<String> response = call(baseRequest("/pages/" + pageId
                + (includeAttachments ? "" : "?includeAttachments=false"), actorId).GET().build());
        if (response.statusCode() == 404) {
            return Optional.empty();
        }
        checkStatus(response);
        JsonNode node = parse(response.body());
        List<String> labels = new ArrayList<>();
        for (JsonNode label : node.path("labels")) {
            labels.add(label.asText(""));
        }
        List<AttachmentView> attachments = new ArrayList<>();
        for (JsonNode attachment : node.path("attachments")) {
            attachments.add(new AttachmentView(attachment.path("id").asLong(),
                    attachment.path("filename").asText(""), attachment.path("checksum").asText(null),
                    attachment.hasNonNull("sizeBytes") ? attachment.get("sizeBytes").asLong() : null));
        }
        JsonNode parent = node.get("parentId");
        return Optional.of(new ImportedPageView(node.path("pageId").asLong(pageId),
                node.path("spaceId").asLong(), parent == null || parent.isNull() ? null : parent.asLong(),
                node.path("title").asText(""), typeOf(node.path("type").asText("")),
                node.path("contentLength").asInt(0), node.path("version").asInt(1),
                node.path("sortOrder").asLong(0), labels, attachments,
                node.path("commentCount").asLong(0),
                node.hasNonNull("attachmentCount") ? node.get("attachmentCount").asLong() : attachments.size(),
                node.hasNonNull("importKey") ? node.get("importKey").asText() : null));
    }

    @Override
    public List<PageRef> findPagesByTitle(long actorId, long spaceId, String title) {
        String query = "?title=" + URLEncoder.encode(title, StandardCharsets.UTF_8);
        HttpResponse<String> response = call(
                baseRequest("/spaces/" + spaceId + "/pages" + query, actorId).GET().build());
        if (response.statusCode() == 404) {
            return List.of();
        }
        checkStatus(response);
        JsonNode node = parse(response.body());
        // 응답은 배열이거나 {pages:[...]} 중 하나다. 위키가 어느 쪽을 주든 같은 목록으로 읽는다.
        JsonNode rows = node.isArray() ? node : node.path("pages");
        List<PageRef> found = new ArrayList<>();
        for (JsonNode row : rows) {
            found.add(new PageRef(row.path("pageId").asLong(row.path("id").asLong()),
                    row.path("spaceId").asLong(spaceId), row.path("title").asText("")));
        }
        return found;
    }

    @Override
    public Optional<SpaceRef> getSpace(long actorId, long spaceId) {
        HttpResponse<String> response = call(baseRequest("/spaces/" + spaceId, actorId).GET().build());
        if (response.statusCode() == 404) {
            return Optional.empty();
        }
        checkStatus(response);
        JsonNode node = parse(response.body());
        return Optional.of(new SpaceRef(node.path("spaceId").asLong(spaceId),
                node.path("key").asText(""), node.path("name").asText("")));
    }

    // -- W3 확장 --------------------------------------------------------

    @Override
    public List<String> appendRevisions(long actorId, long pageId, List<RevisionChunkEntry> revisions) {
        ObjectNode body = json.createObjectNode();
        ArrayNode array = body.putArray("revisions");
        for (RevisionChunkEntry r : revisions) {
            ObjectNode node = array.addObject();
            node.put("position", r.position());
            putNullable(node, "title", r.title());
            node.put("content", r.content());
            putNullable(node, "editorId", r.editorId());
            putNullable(node, "editorName", r.editorName());
            putNullable(node, "savedAt", r.savedAt() == null ? null : r.savedAt().toString());
            putNullable(node, "changeNote", r.changeNote());
        }
        JsonNode response = parse(send(jsonRequest("/pages/" + pageId + "/revisions:batch", actorId, "POST", body))
                .body());
        List<String> outcomes = new ArrayList<>();
        response.path("results").forEach(r -> outcomes.add(r.path("outcome").asText("")));
        return outcomes;
    }

    @Override
    public List<BatchCommentResult> createComments(long actorId, long pageId, List<BatchComment> comments) {
        ObjectNode body = json.createObjectNode();
        ArrayNode array = body.putArray("comments");
        for (BatchComment c : comments) {
            ObjectNode node = array.addObject();
            node.put("importKey", c.importKey());
            putNullable(node, "parentCommentId", c.parentCommentId());
            putNullable(node, "parentImportKey", c.parentImportKey());
            putNullable(node, "authorId", c.authorId());
            putNullable(node, "authorName", c.authorName());
            node.put("body", c.body());
            node.put("createdAt", (c.createdAt() == null ? Instant.now() : c.createdAt()).toString());
        }
        JsonNode response = parse(send(jsonRequest("/pages/" + pageId + "/comments:batch", actorId, "POST", body))
                .body());
        List<BatchCommentResult> results = new ArrayList<>();
        for (JsonNode r : response.path("results")) {
            results.add(new BatchCommentResult(r.path("importKey").asText(null),
                    r.hasNonNull("commentId") ? r.get("commentId").asLong() : null, r.path("outcome").asText("")));
        }
        return results;
    }

    @Override
    public PagesExist pagesExist(long actorId, java.util.Collection<Long> ids, java.util.Collection<String> importKeys) {
        ObjectNode body = json.createObjectNode();
        ArrayNode idArray = body.putArray("ids");
        ids.forEach(idArray::add);
        ArrayNode keyArray = body.putArray("importKeys");
        importKeys.forEach(keyArray::add);
        JsonNode response = parse(send(jsonRequest("/pages:exists", actorId, "POST", body)).body());
        java.util.Set<Long> existing = new java.util.HashSet<>();
        response.path("existing").forEach(n -> existing.add(n.asLong()));
        java.util.Map<String, Long> byKey = new java.util.LinkedHashMap<>();
        response.path("byImportKey").fields().forEachRemaining(e -> byKey.put(e.getKey(), e.getValue().asLong()));
        return new PagesExist(existing, byKey);
    }

    @Override
    public AttachmentPage attachments(long actorId, long pageId, long after, int limit) {
        JsonNode response = parse(send(baseRequest("/pages/" + pageId + "/attachments?after=" + after + "&limit=" + limit,
                actorId).GET().build()).body());
        List<AttachmentView> rows = new ArrayList<>();
        for (JsonNode a : response.path("attachments")) {
            rows.add(new AttachmentView(a.path("id").asLong(), a.path("filename").asText(""),
                    a.path("checksum").asText(null), a.hasNonNull("sizeBytes") ? a.get("sizeBytes").asLong() : null));
        }
        return new AttachmentPage(rows, response.hasNonNull("nextAfter") ? response.get("nextAfter").asLong() : null);
    }

    @Override
    public SpaceCreated createSpace(long actorId, String key, String name) {
        ObjectNode body = json.createObjectNode();
        body.put("key", key);
        body.put("name", name);
        body.putNull("description");
        JsonNode n = parse(send(jsonRequest("/spaces", actorId, "POST", body)).body());
        return new SpaceCreated(n.path("spaceId").asLong(), n.path("key").asText(key), n.path("name").asText(name),
                n.path("outcome").asText(""), n.path("adminGranted").asBoolean(false));
    }

    @Override
    public Optional<SpaceStats> spaceStats(long actorId, long spaceId) {
        HttpResponse<String> response = call(baseRequest("/spaces/" + spaceId + "/stats", actorId).GET().build());
        if (response.statusCode() == 404) {
            return Optional.empty();
        }
        checkStatus(response);
        JsonNode n = parse(response.body());
        return Optional.of(new SpaceStats(n.path("spaceId").asLong(spaceId), n.path("pageCount").asLong(),
                n.path("importedPageCount").asLong(), n.path("attachmentCount").asLong(),
                n.path("attachmentBytes").asLong(), n.path("commentCount").asLong(), n.path("revisionCount").asLong(),
                n.path("openUploadSessions").asLong()));
    }

    @Override
    public void reindexSpace(long actorId, long spaceId) {
        send(jsonRequest("/spaces/" + spaceId + "/reindex", actorId, "POST", json.createObjectNode()));
    }

    @Override
    public KeysetPage<ImportedPageRow> importedPages(long actorId, long spaceId, long after, int limit) {
        JsonNode n = parse(send(baseRequest("/spaces/" + spaceId + "/imported-pages?after=" + after + "&limit=" + limit,
                actorId).GET().build()).body());
        List<ImportedPageRow> rows = new ArrayList<>();
        for (JsonNode p : n.path("pages")) {
            JsonNode parent = p.get("parentId");
            String updated = p.hasNonNull("updatedAt") ? p.get("updatedAt").asText() : null;
            rows.add(new ImportedPageRow(p.path("pageId").asLong(), p.path("importKey").asText(null),
                    parent == null || parent.isNull() ? null : parent.asLong(), p.path("title").asText(""),
                    p.path("type").asText("page"), p.path("version").asInt(1),
                    updated == null ? null : Instant.parse(updated)));
        }
        return new KeysetPage<>(rows, n.hasNonNull("nextAfter") ? n.get("nextAfter").asLong() : null);
    }

    @Override
    public AttachmentKeyset importedAttachments(long actorId, long spaceId, long after, long afterOrigin, int limit) {
        JsonNode n = parse(send(baseRequest("/spaces/" + spaceId + "/imported-attachments?after=" + after
                + "&afterOrigin=" + afterOrigin + "&limit=" + limit, actorId).GET().build()).body());
        List<ImportedAttachmentRow> rows = new ArrayList<>();
        for (JsonNode a : n.path("attachments")) {
            rows.add(new ImportedAttachmentRow(a.path("attachmentId").asLong(), a.path("pageId").asLong(),
                    a.path("importKey").asText(null), a.path("filename").asText(""), a.path("sizeBytes").asLong(),
                    a.path("sha256").asText(null)));
        }
        return new AttachmentKeyset(rows, n.hasNonNull("nextAfter") ? n.get("nextAfter").asLong() : null,
                n.hasNonNull("nextAfterOrigin") ? n.get("nextAfterOrigin").asLong() : null);
    }

    @Override
    public Trashed trashPage(long actorId, long pageId, String expectedImportKey, boolean cascade) {
        ObjectNode body = json.createObjectNode();
        putNullable(body, "expectedImportKey", expectedImportKey);
        body.put("cascade", cascade);
        HttpResponse<String> response = call(jsonRequest("/pages/" + pageId + "/trash", actorId, "POST", body));
        if (response.statusCode() == 404) {
            return new Trashed(pageId, "GONE", List.of(), List.of());
        }
        checkStatus(response);
        JsonNode n = parse(response.body());
        List<Long> trashed = new ArrayList<>();
        n.path("trashedIds").forEach(x -> trashed.add(x.asLong()));
        List<Long> promoted = new ArrayList<>();
        n.path("promotedIds").forEach(x -> promoted.add(x.asLong()));
        return new Trashed(n.path("pageId").asLong(pageId), n.path("outcome").asText(""), trashed, promoted);
    }

    @Override
    public Optional<StorageInfo> storageInfo(long actorId) {
        HttpResponse<String> response = call(baseRequest("/storage-info", actorId).GET().build());
        if (response.statusCode() == 404) {
            return Optional.empty();
        }
        checkStatus(response);
        JsonNode node = parse(response.body());
        return Optional.of(new StorageInfo(node.path("writeBackend").asText("UNKNOWN"),
                node.path("emulator").asBoolean(false), node.path("defaultUploadMode").asText(null),
                node.hasNonNull("maxAttachmentBytes") ? node.get("maxAttachmentBytes").asLong() : null,
                node.hasNonNull("revisionKeepCount") ? node.get("revisionKeepCount").asInt() : null,
                node.hasNonNull("usableBytes") ? node.get("usableBytes").asLong() : null));
    }

    // -- 전송 -------------------------------------------------------

    private HttpRequest.Builder baseRequest(String path, long actorId) {
        URI uri = properties.resolve(path);
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(properties.requestTimeout())
                .header(ACTOR_HEADER, String.valueOf(actorId))
                .header("Accept", "application/json");
        if (!properties.internalToken().isBlank()) {
            builder.header(INTERNAL_TOKEN_HEADER, properties.internalToken());
        }
        if (ImportRequestContext.deferIndexing()) {
            builder.header("X-Import-Defer-Indexing", "true");
        }
        return builder;
    }

    private HttpRequest jsonRequest(String path, long actorId, String method, ObjectNode body) {
        return baseRequest(path, actorId)
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();
    }

    /** 보내고 상태를 검사한다. 본문이 필요 없는 호출은 결과를 버린다. */
    private HttpResponse<String> send(HttpRequest request) {
        HttpResponse<String> response = call(request);
        checkStatus(response);
        return response;
    }

    private HttpResponse<String> call(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException exception) {
            log.error("위키 import API에 닿지 못했다: {} {}", request.method(), request.uri().getPath(), exception);
            throw MigrationStageException.retryable(WikiImportCodes.UNAVAILABLE);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw MigrationStageException.retryable(WikiImportCodes.UNAVAILABLE);
        }
    }

    /**
     * 상태 코드를 단계 실패로 옮긴다. 5xx·429는 다시 시도할 수 있는 실패고, 나머지 4xx는 같은
     * 본문을 다시 보내도 같은 답이 온다. 위키의 오류 계약({@code {"error"}})을 로그에 남긴다 —
     * 토큰은 요청 헤더에만 있으므로 여기 실리지 않는다.
     */
    private void checkStatus(HttpResponse<String> response) {
        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            return;
        }
        String message = errorMessage(response.body());
        String path = response.uri().getPath();
        if (status == 429) {
            // 위키 import 벌크헤드(D-12)가 꽉 찼다. 시도 횟수를 소모하지 않고 Retry-After만큼 미룬다 —
            // 이관이 몰려 위키가 스스로를 지키는 중인데 항목이 데드레터가 되면 안 된다.
            java.time.Duration retryAfter = com.platform.migrationservice.migration.ratelimit.RetryAfter.parse(
                    response.headers().firstValue("Retry-After"), java.time.Instant.now());
            log.warn("위키 import API 속도 제한: path={} retryAfter={}", path, retryAfter);
            throw MigrationStageException.throttled(WikiImportCodes.THROTTLED, retryAfter);
        }
        if (status >= 500) {
            log.error("위키 import API 실패(재시도): status={} path={} error={}", status, path, message);
            throw MigrationStageException.retryable(WikiImportCodes.UNAVAILABLE);
        }
        if (status == 404) {
            log.warn("위키 import API 대상 없음: path={} error={}", path, message);
            throw MigrationStageException.permanent(WikiImportCodes.NOT_FOUND);
        }
        if (status == 409) {
            log.warn("위키 import API 상태 충돌: path={} error={}", path, message);
            throw MigrationStageException.permanent(WikiImportCodes.CONFLICT);
        }
        log.error("위키 import API 거부: status={} path={} error={}", status, path, message);
        throw MigrationStageException.permanent(WikiImportCodes.REJECTED);
    }

    private JsonNode parse(String body) {
        try {
            return json.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (IOException exception) {
            log.error("위키 import API 응답을 이해할 수 없다", exception);
            throw MigrationStageException.permanent(WikiImportCodes.REJECTED);
        }
    }

    private String errorMessage(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        try {
            return json.readTree(body).path("error").asText("");
        } catch (IOException exception) {
            return "";
        }
    }

    // -- 본문 조립 ---------------------------------------------------

    private static InputStream streamOf(byte[] preamble, Path file, byte[] epilogue) {
        try {
            return new SequenceInputStream(new SequenceInputStream(
                    new ByteArrayInputStream(preamble), Files.newInputStream(file)),
                    new ByteArrayInputStream(epilogue));
        } catch (IOException exception) {
            // 스테이징 파일이 사라졌다 — 다음 시도가 원본에서 다시 받으면 된다.
            throw MigrationStageException.retryable(WikiImportCodes.UNAVAILABLE);
        }
    }

    private static void appendField(StringBuilder out, String boundary, String name, String value) {
        out.append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"").append(name).append("\"\r\n")
                .append("Content-Type: text/plain; charset=UTF-8\r\n\r\n")
                .append(value).append("\r\n");
    }

    /** 헤더에 넣을 파일명 — 비ASCII는 `_`로 눕힌다(진짜 이름은 filename 필드로 간다). */
    private static String asciiName(String filename) {
        StringBuilder out = new StringBuilder(filename.length());
        for (char character : filename.toCharArray()) {
            out.append(character < 128 && character != '"' && character != '\\' && character >= 0x20
                    ? character : '_');
        }
        return out.toString();
    }

    private ArrayNode stringArray(List<String> values) {
        ArrayNode array = json.createArrayNode();
        values.forEach(array::add);
        return array;
    }

    private ArrayNode principalArray(List<RestrictionPrincipal> principals) {
        ArrayNode array = json.createArrayNode();
        for (RestrictionPrincipal principal : principals) {
            ObjectNode node = array.addObject();
            node.put("type", principal.type());
            node.put("id", principal.id());
        }
        return array;
    }

    private static void putNullable(ObjectNode node, String field, String value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }

    private static void putNullable(ObjectNode node, String field, Long value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value.longValue());
        }
    }

    private static void putNullable(ObjectNode node, String field, Integer value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value.intValue());
        }
    }

    private static ImportedPageType typeOf(String raw) {
        return "BLOG".equalsIgnoreCase(raw) ? ImportedPageType.BLOG : ImportedPageType.PAGE;
    }

    private static AttachmentOutcome outcomeOf(String raw) {
        try {
            return AttachmentOutcome.valueOf(raw);
        } catch (IllegalArgumentException exception) {
            // 위키가 판정을 알려주지 않으면 "새로 만들었다"로 본다 — 이 값은 보고용일 뿐이다.
            return AttachmentOutcome.CREATED;
        }
    }
}
