package com.platform.migrationservice.wiki;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 위키 내부 import API(설계 §2)를 흉내 내는 인메모리 서버.
 *
 * 왜 인메모리 페이크가 아니라 **진짜 HTTP 서버**인가: 이관 엔진이 위키와 만나는 유일한 자리가
 * {@link WikiImportClient}이고, 거기서 틀리기 쉬운 것이 JSON 필드 이름·multipart 조립·오류
 * 상태 코드 해석이다. 인터페이스를 가짜 구현으로 갈아 끼우면 그 셋이 전부 테스트를 빠져나간다.
 *
 * 여기 구현한 규칙은 계약이 요구하는 것만이다 — 알림·구독·감사·권한 검사는 없다(그게 이 API가
 * 따로 있는 이유다). 위키 쪽 실제 구현과 어긋나는 부분이 생기면 여기가 아니라 계약 문서를 먼저 고친다.
 */
public class FakeWikiImportServer {

    /** 테스트가 쓰는 내부 토큰. 이 값이 아니면 401이다 — 클라이언트가 헤더를 빠뜨리면 여기서 걸린다. */
    public static final String INTERNAL_TOKEN = "test-internal-token";

    private static final String PREFIX = "/internal/wiki/import";

    private final ObjectMapper json = new ObjectMapper();
    private final HttpServer server;
    private final Map<Long, FakeSpace> spaces = new LinkedHashMap<>();
    private final Map<Long, FakePage> pages = new LinkedHashMap<>();
    private final Map<Long, FakeComment> comments = new LinkedHashMap<>();
    private final AtomicLong spaceIds = new AtomicLong(500);
    private final AtomicLong pageIds = new AtomicLong(1000);
    private final AtomicLong attachmentIds = new AtomicLong(2000);
    private final AtomicLong commentIds = new AtomicLong(3000);

    /** 마지막 요청이 실어 온 X-Actor-Id — 엔진이 잡 요청자를 제대로 싣는지 확인할 때 쓴다. */
    public volatile Long lastActorId;

    /** 0이 아니면 다음 요청 한 건을 이 상태로 거절한다 — 장애 전파를 태우는 스위치다. */
    private volatile int failNextStatus;

    /** 비어 있지 않으면 경로에 이 조각이 든 요청만 거절한다(예: "/attachments"). */
    private volatile String failNextPath = "";

    public FakeWikiImportServer() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException exception) {
            throw new IllegalStateException("가짜 위키 서버를 열지 못했다", exception);
        }
        server.createContext(PREFIX, this::dispatch);
        server.createContext("/__storage", this::storage);
        server.setExecutor(null);
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public void stop() {
        server.stop(0);
    }

    // -- 테스트가 들여다보는 상태 -------------------------------------

    public void reset() {
        spaces.clear();
        pages.clear();
        comments.clear();
        lastActorId = null;
        failNextStatus = 0;
        failNextPath = "";
        sessions.clear();
        attachmentOrigins.clear();
        partLog.clear();
        rawUploads.set(0);
        moves.clear();
        contentReplaces.set(0);
        rawFailStatus = 0;
        uploadMode = "proxy";
        presignUnreachable = false;
        rawMaxBytes = 16L * 1024 * 1024;
        partSizeBytes = 5L * 1024 * 1024;
        goneAtPart = 0;
        failAtPart = 0;
        busyAtPart = 0;
        revisionKeepCount = 100;
        busyTimes.set(0);
        sessionGets.set(0);
        verifyAsync = false;
        legacyStorageInfo = false;
        commentOrigins.clear();
        spaceKeys.clear();
        deferredWrites.set(0);
        indexedWrites.set(0);
        reindexRequests.clear();
        existsCalls.set(0);
        revisionBatches.set(0);
        commentBatches.set(0);
    }

    /** 다음 요청 한 건만 이 상태로 거절한다(예: 503 — 위키가 잠깐 죽은 상황). */
    public void failNextWith(int status) {
        failNextWith(status, "");
    }

    /**
     * 경로에 {@code pathFragment}가 든 다음 요청 한 건만 거절한다.
     *
     * 단계 중간의 한 호출만 골라 죽이려면 이 형태가 필요하다 — RESOLVE는 문서 생성·첨부 업로드·
     * 댓글을 잇달아 부르므로, 무조건 다음 한 건을 죽이면 어느 것이 죽는지가 순서에 달린다.
     */
    public void failNextWith(int status, String pathFragment) {
        failNextStatus = status;
        failNextPath = pathFragment == null ? "" : pathFragment;
    }

    /** 대상 스페이스 하나를 심는다. 이관은 이미 있는 스페이스로만 들어간다. */
    public long putSpace(String name) {
        long id = spaceIds.incrementAndGet();
        spaces.put(id, new FakeSpace(id, name));
        return id;
    }

    public List<FakePage> pages() {
        return List.copyOf(pages.values());
    }

    public int pageCount() {
        return pages.size();
    }

    public FakePage pageTitled(String title) {
        return pages.values().stream()
                .filter(page -> title.equals(page.title))
                .findFirst()
                .orElseThrow(() -> new AssertionError("문서를 찾을 수 없다: " + title));
    }

    public FakePage page(long pageId) {
        FakePage page = pages.get(pageId);
        if (page == null) {
            throw new AssertionError("문서를 찾을 수 없다: " + pageId);
        }
        return page;
    }

    /** 사람이 문서를 지운 상황을 만든다(재실행이 다시 만드는지 보는 시나리오). */
    public void removePage(long pageId) {
        pages.remove(pageId);
    }

    /** 사람이 제목을 고친 상황을 만든다(VERIFY 대조 실패 시나리오). */
    public void retitle(long pageId, String title) {
        page(pageId).title = title;
    }

    /** 사람이 첨부를 지운 상황을 만든다(VERIFY 첨부 대조 시나리오). */
    public void removeAttachment(long pageId, String filename) {
        page(pageId).attachments.removeIf(attachment -> attachment.filename.equals(filename));
    }

    /** 사람이 댓글을 지운 상황을 만든다(VERIFY 댓글 수 대조·재실행 시나리오). */
    public void removeComment(long commentId) {
        comments.remove(commentId);
    }

    /** 같은 제목의 문서를 하나 더 심는다 — 제목 링크 모호 판정을 태우는 자리다. */
    public long putPage(long spaceId, String title, String content) {
        long id = pageIds.incrementAndGet();
        FakePage page = new FakePage(id, spaceId, null, "page", title, content);
        pages.put(id, page);
        return id;
    }

    public List<FakeComment> commentsOf(long pageId) {
        return comments.values().stream()
                .filter(comment -> comment.pageId == pageId)
                .sorted(Comparator.comparing((FakeComment comment) -> comment.createdAt)
                        .thenComparingLong(comment -> comment.id))
                .toList();
    }

    // -- 라우팅 ------------------------------------------------------

    private void dispatch(HttpExchange exchange) throws IOException {
        try {
            if (!INTERNAL_TOKEN.equals(exchange.getRequestHeaders().getFirst("X-Internal-Token"))) {
                respondError(exchange, 401, "내부 토큰이 올바르지 않습니다");
                return;
            }
            String actor = exchange.getRequestHeaders().getFirst("X-Actor-Id");
            if (actor == null || actor.isBlank()) {
                respondError(exchange, 400, "요청자를 알 수 없습니다");
                return;
            }
            lastActorId = Long.parseLong(actor);

            int forced = failNextStatus;
            if (forced != 0 && exchange.getRequestURI().getPath().contains(failNextPath)) {
                failNextStatus = 0;
                failNextPath = "";
                respondError(exchange, forced, "위키가 지금은 응답할 수 없습니다");
                return;
            }

            String path = exchange.getRequestURI().getPath().substring(PREFIX.length());
            String method = exchange.getRequestMethod();
            String[] segments = Arrays.stream(path.split("/"))
                    .filter(segment -> !segment.isBlank())
                    .toArray(String[]::new);
            route(exchange, method, segments);
        } catch (AssertionError | RuntimeException exception) {
            respondError(exchange, 500, String.valueOf(exception.getMessage()));
        } finally {
            exchange.close();
        }
    }

    private void route(HttpExchange exchange, String method, String[] segments) throws IOException {
        countWrite(exchange, method);
        if (routeUploads(exchange, method, segments) || routeW3(exchange, method, segments)) {
            return;
        }
        if (segments.length == 1 && segments[0].equals("pages") && method.equals("POST")) {
            createPage(exchange);
            return;
        }
        if (segments.length == 2 && segments[0].equals("pages")) {
            long pageId = Long.parseLong(segments[1]);
            if (method.equals("PUT")) {
                updatePage(exchange, pageId);
                return;
            }
            if (method.equals("GET")) {
                readPage(exchange, pageId);
                return;
            }
        }
        if (segments.length == 3 && segments[0].equals("pages")) {
            long pageId = Long.parseLong(segments[1]);
            switch (segments[2]) {
                case "content" -> {
                    if (method.equals("PUT")) {
                        replaceContent(exchange, pageId);
                        return;
                    }
                }
                case "order" -> {
                    if (method.equals("PUT")) {
                        reorder(exchange, pageId);
                        return;
                    }
                }
                case "move" -> {
                    if (method.equals("POST")) {
                        move(exchange, pageId);
                        return;
                    }
                }
                case "attachments" -> {
                    if (method.equals("POST")) {
                        uploadAttachment(exchange, pageId);
                        return;
                    }
                }
                case "comments" -> {
                    if (method.equals("POST")) {
                        createComment(exchange, pageId);
                        return;
                    }
                }
                case "restrictions" -> {
                    if (method.equals("PUT")) {
                        replaceRestrictions(exchange, pageId);
                        return;
                    }
                }
                default -> { }
            }
        }
        if (segments.length == 2 && segments[0].equals("comments") && method.equals("GET")) {
            long commentId = Long.parseLong(segments[1]);
            FakeComment comment = comments.get(commentId);
            if (comment != null) {
                respond(exchange, 200, "{\"commentId\":" + commentId
                        + ",\"pageId\":" + comment.pageId()
                        + ",\"parentCommentId\":" + (comment.parentId() == null ? "null" : comment.parentId())
                        + ",\"createdAt\":" + quote(comment.createdAt().toString()) + "}");
            } else {
                respondError(exchange, 404, "댓글을 찾을 수 없습니다");
            }
            return;
        }
        if (segments.length == 2 && segments[0].equals("spaces") && method.equals("GET")) {
            readSpace(exchange, Long.parseLong(segments[1]));
            return;
        }
        if (segments.length == 3 && segments[0].equals("spaces") && segments[2].equals("pages")
                && method.equals("GET")) {
            findByTitle(exchange, Long.parseLong(segments[1]));
            return;
        }
        respondError(exchange, 404, "없는 경로입니다");
    }

    // -- 핸들러 ------------------------------------------------------

    private void createPage(HttpExchange exchange) throws IOException {
        JsonNode body = readJson(exchange);
        long spaceId = body.path("spaceId").asLong();
        if (!spaces.containsKey(spaceId)) {
            respondError(exchange, 404, "스페이스를 찾을 수 없습니다: " + spaceId);
            return;
        }
        String importKey = nullableText(body, "importKey");
        if (importKey != null) {
            FakePage existing = pages.values().stream().filter(p -> importKey.equals(p.importKey) && !p.trashed)
                    .findFirst().orElse(null);
            if (existing != null) {
                respond(exchange, 200, "{\"pageId\":" + existing.id + ",\"version\":" + existing.version
                        + ",\"outcome\":\"EXISTING\",\"issues\":[]}");
                return;
            }
        }
        Integer historySlots = body.hasNonNull("historySlots") ? body.get("historySlots").asInt() : null;
        if (historySlots != null && historySlots > revisionKeepCount - 1) {
            respondError(exchange, 400, "historySlots는 리비전 보관 개수 - 1 이하여야 합니다");
            return;
        }
        if (historySlots != null && body.path("revisions").size() > 0) {
            respondError(exchange, 400, "revisions와 historySlots는 함께 보낼 수 없습니다");
            return;
        }
        long pageId = pageIds.incrementAndGet();
        FakePage page = new FakePage(pageId, spaceId, nullableLong(body, "parentId"),
                body.path("type").asText("page").toLowerCase(Locale.ROOT),
                body.path("title").asText(""), body.path("content").asText(""));
        page.createdAt = Instant.parse(body.path("createdAt").asText());
        page.updatedAt = Instant.parse(body.path("updatedAt").asText());
        // authorId가 오면 그 사람이 쓴 문서고, 없으면 X-Actor-Id가 작성자로 눕고 이름이 표시로 남는다.
        Long authorId = nullableLong(body, "authorId");
        boolean mapped = authorId != null;
        page.authorId = mapped ? authorId : lastActorId;
        page.importedAuthorName = mapped ? null : nullableText(body, "importedAuthorName");
        page.importedSourceUrl = mapped ? null : nullableText(body, "sourceUrl");
        page.labels.addAll(normalizedLabels(body.path("labels")));
        Long sortOrder = nullableLong(body, "sortOrder");
        page.sortOrder = sortOrder != null ? sortOrder : nextSortOrder(spaceId, page.parentId);

        // 지난 버전이 오면 1..k로 깔고 현재본을 k+1로 둔다(§2 POST /pages).
        int version = 0;
        for (JsonNode revision : body.path("revisions")) {
            version++;
            page.revisions.add(new FakeRevision(revision.path("version").asInt(version),
                    revision.path("title").asText(page.title), revision.path("content").asText(""),
                    nullableText(revision, "editorName"), nullableText(revision, "changeNote"),
                    instantOrNull(nullableText(revision, "savedAt"))));
        }
        if (historySlots != null) {
            version = historySlots;
            page.historySlots = historySlots;
        }
        page.importKey = importKey;
        version++;
        page.version = version;
        // 현재본 리비전의 편집자 이름은 imported_author_name과 같은 값이다 — 대조된 작성자는
        // 둘 다 비어 우리 사용자로 보인다.
        page.revisions.add(new FakeRevision(version, page.title, page.content,
                page.importedAuthorName, null, page.updatedAt));
        pages.put(pageId, page);

        respond(exchange, 201, "{\"pageId\":" + pageId + ",\"version\":" + version
                + ",\"outcome\":\"CREATED\",\"issues\":[]}");
    }

    private void updatePage(HttpExchange exchange, long pageId) throws IOException {
        FakePage page = pages.get(pageId);
        if (page == null) {
            respondError(exchange, 404, "문서를 찾을 수 없습니다: " + pageId);
            return;
        }
        JsonNode body = readJson(exchange);
        page.title = body.path("title").asText(page.title);
        page.content = body.path("content").asText(page.content);
        page.updatedAt = Instant.parse(body.path("updatedAt").asText());
        page.labels.clear();
        page.labels.addAll(normalizedLabels(body.path("labels")));
        // 재이관은 순번을 받지 않는다 — 순서 변경은 PUT /order로 따로 온다(계약).
        boolean reimportMapped = nullableLong(body, "editorId") != null;
        page.importedAuthorName = reimportMapped ? null : nullableText(body, "editorName");
        page.importedSourceUrl = reimportMapped ? null : nullableText(body, "sourceUrl");
        page.version++;
        page.revisions.add(new FakeRevision(page.version, page.title, page.content,
                reimportMapped ? null : nullableText(body, "editorName"),
                nullableText(body, "changeNote"), page.updatedAt));
        respond(exchange, 200, "{\"pageId\":" + pageId + ",\"version\":" + page.version
                + ",\"issues\":[]}");
    }

    /** 본문 교체(PUT content) 호출 수 — 재시도가 본문을 중복으로 고치지 않는지 본다. */
    public final java.util.concurrent.atomic.AtomicInteger contentReplaces = new java.util.concurrent.atomic.AtomicInteger();

    private void replaceContent(HttpExchange exchange, long pageId) throws IOException {
        contentReplaces.incrementAndGet();
        FakePage page = pages.get(pageId);
        if (page == null) {
            respondError(exchange, 404, "문서를 찾을 수 없습니다: " + pageId);
            return;
        }
        JsonNode body = readJson(exchange);
        String content = body.path("content").asText("");
        boolean changed = !content.equals(page.content);
        // E-2.5: 같은 본문이면 버전과 무관하게 no-op. 본문이 다르고 expectedVersion이 현재와 다르면 409.
        if (changed && body.hasNonNull("expectedVersion") && body.get("expectedVersion").asInt() != page.version) {
            respondError(exchange, 409, "다른 사용자가 먼저 수정했습니다 (현재 버전 " + page.version + ", 요청 "
                    + body.get("expectedVersion").asInt() + ")");
            return;
        }
        if (!changed) {
            respond(exchange, 200, "{\"pageId\":" + pageId + ",\"version\":" + page.version + ",\"changed\":false}");
            return;
        }
        if (body.path("bumpVersion").asBoolean(false)) {
            page.content = content;
            page.version++;
            page.revisions.add(new FakeRevision(page.version, page.title, content, null,
                    nullableText(body, "changeNote"), page.updatedAt));
        } else {
            // 버전을 올리지 않는 본문 교체 — 현재 리비전의 본문도 함께 바꿔 이력이 거짓이 되지 않게 한다.
            page.content = content;
            if (!page.revisions.isEmpty()) {
                page.revisions.get(page.revisions.size() - 1).content = content;
            }
        }
        respond(exchange, 200, "{\"pageId\":" + pageId + ",\"version\":" + page.version
                + ",\"changed\":" + changed + "}");
    }

    private void reorder(HttpExchange exchange, long pageId) throws IOException {
        FakePage page = pages.get(pageId);
        if (page == null) {
            respondError(exchange, 404, "문서를 찾을 수 없습니다: " + pageId);
            return;
        }
        long sortOrder = readJson(exchange).path("sortOrder").asLong();
        boolean changed = page.sortOrder != sortOrder;
        page.sortOrder = sortOrder;
        respond(exchange, 200, "{\"pageId\":" + pageId + ",\"sortOrder\":" + sortOrder
                + ",\"changed\":" + changed + "}");
    }

    /** 이동 요청 기록(테스트가 순서·횟수를 본다). */
    public final List<long[]> moves = new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * {@code POST /pages/{id}/move} {parentId|null, position|null, expectedVersion|null} — 위키 E-2.11과 같은 규칙.
     * 없는 문서·부모 404 · 다른 스페이스 부모·자기/자손 아래·블로그·음수 position 400 · 보관(휴지통) 문서·부모·버전 불일치 409.
     * position은 새 부모의 형제(옮기는 문서 제외) 목록에서 0부터, null이면 같은 부모는 제자리·다른 부모는 맨 뒤.
     * 이미 그 부모·그 자리면 UNCHANGED. 리비전·버전을 올리지 않는다.
     */
    private void move(HttpExchange exchange, long pageId) throws IOException {
        FakePage page = pages.get(pageId);
        if (page == null) {
            respondError(exchange, 404, "페이지 없음: " + pageId);
            return;
        }
        JsonNode body = readJson(exchange);
        Long parentId = body.hasNonNull("parentId") ? body.path("parentId").asLong() : null;
        Long position = body.hasNonNull("position") ? body.path("position").asLong() : null;
        if (position != null && position < 0) {
            respondError(exchange, 400, "position은 0 이상이어야 합니다");
            return;
        }
        if (page.trashed) {
            respondError(exchange, 409, "보관된 문서는 옮길 수 없습니다");
            return;
        }
        if (body.hasNonNull("expectedVersion") && body.path("expectedVersion").asLong() != page.version) {
            respondError(exchange, 409, "다른 사용자가 먼저 수정했습니다");
            return;
        }
        if ("BLOG".equals(page.type)) {
            respondError(exchange, 400, "블로그 글은 트리에 속하지 않아 옮길 수 없습니다");
            return;
        }
        if (parentId != null) {
            FakePage parent = pages.get(parentId);
            if (parent == null) {
                respondError(exchange, 404, "부모 페이지 없음: " + parentId);
                return;
            }
            if (parent.spaceId != page.spaceId) {
                respondError(exchange, 400, "다른 스페이스로는 옮길 수 없습니다");
                return;
            }
            if (parent.trashed) {
                respondError(exchange, 409, "보관된 부모 아래로는 옮길 수 없습니다");
                return;
            }
            for (FakePage cursor = parent; cursor != null;
                 cursor = cursor.parentId == null ? null : pages.get(cursor.parentId)) {
                if (cursor.id == pageId) {
                    respondError(exchange, 400, "문서를 자기 하위로 옮길 수 없습니다");
                    return;
                }
            }
        }
        boolean sameParent = java.util.Objects.equals(page.parentId, parentId);
        Long oldParent = page.parentId;
        // 새 부모의 트리 형제(블로그·보관 제외, 옮기는 문서 제외)를 정렬 순으로, 그 사이 position 자리에 넣고 1..n으로 다시 매긴다
        List<FakePage> siblings = treeSiblings(page.spaceId, parentId, pageId);
        int current = -1;
        if (sameParent) {
            List<FakePage> withMe = treeSiblings(page.spaceId, parentId, -1);
            current = withMe.indexOf(page);
        }
        int target = position == null ? (sameParent ? current : siblings.size())
                : (int) Math.min(position, siblings.size());
        boolean unchanged = sameParent && target == current;
        siblings.add(Math.max(0, target), page);
        page.parentId = parentId;
        for (int index = 0; index < siblings.size(); index++) {
            siblings.get(index).sortOrder = index + 1;
        }
        if (!sameParent) {
            List<FakePage> left = treeSiblings(page.spaceId, oldParent, pageId);
            for (int index = 0; index < left.size(); index++) {
                left.get(index).sortOrder = index + 1;
            }
        }
        position = (long) siblings.indexOf(page);
        moves.add(new long[]{pageId, parentId == null ? -1 : parentId, position == null ? -1 : position});
        respond(exchange, 200, "{\"pageId\":" + pageId + ",\"parentId\":" + (parentId == null ? "null" : parentId)
                + ",\"position\":" + position + ",\"sortOrder\":" + page.sortOrder
                + ",\"version\":" + page.version + ",\"outcome\":\"" + (unchanged ? "UNCHANGED" : "MOVED")
                + "\"}");
    }

    /** 한 부모 아래 트리 형제(블로그·보관 제외), 정렬 순. {@code exclude}는 뺀다. */
    private List<FakePage> treeSiblings(long spaceId, Long parentId, long exclude) {
        List<FakePage> result = new ArrayList<>();
        for (FakePage candidate : pages.values()) {
            if (candidate.spaceId == spaceId && candidate.id != exclude && !candidate.trashed
                    && !"BLOG".equals(candidate.type) && java.util.Objects.equals(candidate.parentId, parentId)) {
                result.add(candidate);
            }
        }
        result.sort(java.util.Comparator.comparingLong((FakePage p) -> p.sortOrder).thenComparingLong(p -> p.id));
        return result;
    }

    private void uploadAttachment(HttpExchange exchange, long pageId) throws IOException {
        FakePage page = pages.get(pageId);
        if (page == null) {
            respondError(exchange, 404, "문서를 찾을 수 없습니다: " + pageId);
            return;
        }
        Multipart parsed = Multipart.parse(exchange);
        String filename = parsed.field("filename");
        String contentType = parsed.field("contentType");
        String checksum = parsed.field("checksum");
        if (filename == null || parsed.file == null) {
            respondError(exchange, 400, "첨부 파일이 없습니다");
            return;
        }
        FakeAttachment existing = page.attachments.stream()
                .filter(attachment -> attachment.filename.equals(filename))
                .findFirst().orElse(null);
        String outcome;
        FakeAttachment attachment;
        if (existing == null) {
            attachment = new FakeAttachment(attachmentIds.incrementAndGet(), filename, contentType,
                    parsed.file.length, checksum);
            page.attachments.add(attachment);
            outcome = "CREATED";
        } else if (existing.checksum != null && existing.checksum.equals(checksum)) {
            // 같은 이름·같은 내용이면 아무것도 하지 않는다 — 재이관이 버전만 쌓는 것을 막는 자리다.
            attachment = existing;
            outcome = "UNCHANGED";
        } else {
            existing.version++;
            existing.contentType = contentType;
            existing.size = parsed.file.length;
            existing.checksum = checksum;
            attachment = existing;
            outcome = "NEW_VERSION";
        }
        respond(exchange, 200, "{\"attachmentId\":" + attachment.id
                + ",\"inlineUrl\":\"/api/wiki/attachments/" + attachment.id + "/inline\""
                + ",\"downloadUrl\":\"/api/wiki/attachments/" + attachment.id + "\""
                + ",\"outcome\":\"" + outcome + "\"}");
    }

    private void createComment(HttpExchange exchange, long pageId) throws IOException {
        if (!pages.containsKey(pageId)) {
            respondError(exchange, 404, "문서를 찾을 수 없습니다: " + pageId);
            return;
        }
        JsonNode body = readJson(exchange);
        long commentId = commentIds.incrementAndGet();
        Long commentAuthor = nullableLong(body, "authorId");
        FakeComment comment = new FakeComment(commentId, pageId, nullableLong(body, "parentCommentId"),
                commentAuthor == null ? lastActorId : commentAuthor,
                commentAuthor == null ? nullableText(body, "authorName") : null,
                body.path("body").asText(""), Instant.parse(body.path("createdAt").asText()));
        comments.put(commentId, comment);
        respond(exchange, 201, "{\"commentId\":" + commentId + "}");
    }

    private void replaceRestrictions(HttpExchange exchange, long pageId) throws IOException {
        FakePage page = pages.get(pageId);
        if (page == null) {
            respondError(exchange, 404, "문서를 찾을 수 없습니다: " + pageId);
            return;
        }
        JsonNode body = readJson(exchange);
        page.viewRestrictions.clear();
        page.editRestrictions.clear();
        for (JsonNode principal : body.path("view")) {
            page.viewRestrictions.add(new FakePrincipal(principal.path("type").asText(""),
                    principal.path("id").asLong()));
        }
        for (JsonNode principal : body.path("edit")) {
            page.editRestrictions.add(new FakePrincipal(principal.path("type").asText(""),
                    principal.path("id").asLong()));
        }
        respond(exchange, 204, "");
    }

    private void readPage(HttpExchange exchange, long pageId) throws IOException {
        FakePage page = pages.get(pageId);
        if (page == null || page.trashed) {
            respondError(exchange, 404, "문서를 찾을 수 없습니다: " + pageId);
            return;
        }
        StringBuilder out = new StringBuilder("{\"pageId\":").append(page.id)
                .append(",\"spaceId\":").append(page.spaceId)
                .append(",\"parentId\":").append(page.parentId == null ? "null" : page.parentId)
                .append(",\"title\":").append(quote(page.title))
                .append(",\"type\":\"").append(page.type).append('"')
                .append(",\"contentLength\":").append(page.content == null ? 0 : page.content.length())
                .append(",\"version\":").append(page.version)
                .append(",\"sortOrder\":").append(page.sortOrder)
                .append(",\"commentCount\":").append(commentsOf(pageId).size())
                .append(",\"attachmentCount\":").append(page.attachments.size())
                .append(",\"importKey\":").append(quote(page.importKey))
                .append(",\"labels\":[");
        out.append(String.join(",", page.labels.stream().map(FakeWikiImportServer::quote).toList()));
        out.append("],\"attachments\":[");
        List<String> attachments = new ArrayList<>();
        boolean include = !"false".equals(queryParam(exchange, "includeAttachments"));
        for (FakeAttachment attachment : include ? page.attachments : List.<FakeAttachment>of()) {
            attachments.add("{\"id\":" + attachment.id + ",\"filename\":" + quote(attachment.filename)
                    + ",\"checksum\":" + quote(attachment.checksum) + "}");
        }
        out.append(String.join(",", attachments)).append("]}");
        respond(exchange, 200, out.toString());
    }

    private void readSpace(HttpExchange exchange, long spaceId) throws IOException {
        FakeSpace space = spaces.get(spaceId);
        if (space == null) {
            respondError(exchange, 404, "스페이스를 찾을 수 없습니다: " + spaceId);
            return;
        }
        respond(exchange, 200, "{\"spaceId\":" + spaceId + ",\"key\":" + quote("SP" + spaceId)
                + ",\"name\":" + quote(space.name) + "}");
    }

    private void findByTitle(HttpExchange exchange, long spaceId) throws IOException {
        String title = queryParam(exchange, "title");
        List<String> rows = new ArrayList<>();
        for (FakePage page : pages.values()) {
            if (page.spaceId == spaceId && page.title != null && page.title.equalsIgnoreCase(title)) {
                rows.add("{\"pageId\":" + page.id + ",\"title\":" + quote(page.title)
                        + ",\"type\":\"" + page.type + "\"}");
            }
        }
        respond(exchange, 200, "{\"pages\":[" + String.join(",", rows) + "]}");
    }

    // -- 보조 -------------------------------------------------------

    private long nextSortOrder(long spaceId, Long parentId) {
        long max = -1;
        for (FakePage page : pages.values()) {
            if (page.spaceId == spaceId && java.util.Objects.equals(page.parentId, parentId)) {
                max = Math.max(max, page.sortOrder);
            }
        }
        return max + 1;
    }

    /** 위키의 라벨 규칙 — 소문자·공백은 하이픈·중복 제거. VERIFY의 라벨 수 대조가 이것에 기댄다. */
    private static List<String> normalizedLabels(JsonNode labels) {
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (JsonNode label : labels) {
            String value = label.asText("").trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", "-");
            if (!value.isEmpty() && value.length() <= 64) {
                normalized.add(value);
            }
        }
        return List.copyOf(normalized);
    }

    private JsonNode readJson(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        return json.readTree(body.length == 0 ? "{}".getBytes(StandardCharsets.UTF_8) : body);
    }

    private static String queryParam(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) {
            return "";
        }
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0 && pair.substring(0, equals).equals(name)) {
                return URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    private static Long nullableLong(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asLong();
    }

    private static String nullableText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static Instant instantOrNull(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }

    private static String quote(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder out = new StringBuilder("\"");
        for (char character : value.toCharArray()) {
            switch (character) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (character < 0x20) {
                        out.append(String.format("\\u%04x", (int) character));
                    } else {
                        out.append(character);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    private void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
        if (bytes.length == 0) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    /** 오류 계약은 위키와 같다 — `{"error": 메시지}`. */
    private void respondError(HttpExchange exchange, int status, String message) throws IOException {
        respond(exchange, status, "{\"error\":" + quote(message) + "}");
    }


    // -- W2 업로드 계약(E-2.1~E-2.3) ------------------------------------------------

    /** proxy | presigned — 세션을 어떤 모드로 열지. presigned면 파트 대상이 가짜 저장소 절대 URL이다. */
    public volatile String uploadMode = "proxy";
    /** presigned URL이 가리키는 저장소가 닿지 않는 주소인가(엔진이 proxy로 강등하는지 본다). */
    public volatile boolean presignUnreachable;
    public volatile long rawMaxBytes = 16L * 1024 * 1024;
    public volatile long partSizeBytes = 5L * 1024 * 1024;
    /** 이 번호의 파트를 받는 순간 저장소가 업로드를 지운 것처럼(UPLOAD_GONE) 만든다(한 번). */
    public volatile int goneAtPart;
    /** 이 파트를 "다른 요청이 쓰는 중"(409, 세션은 OPEN)으로 busyTimes번 거절한다(E-2.3 파트 잠금). */
    public volatile int busyAtPart;
    public final java.util.concurrent.atomic.AtomicInteger busyTimes = new java.util.concurrent.atomic.AtomicInteger();
    /** 가짜 원장 id — 키마다 결정적이고 양수(정렬 키). */
    private static long originIdOf(String key) {
        return (key.hashCode() & 0x7fffffffL) + 1;
    }

    /** 위키 리비전 보관 개수(storage-info) — historySlots 상한은 이 값 − 1(E-2.5). */
    public volatile int revisionKeepCount = 100;

    /** GET /uploads/{id} 호출 수(presigned TTL 연장 조회 확인). */
    public final java.util.concurrent.atomic.AtomicInteger sessionGets = new java.util.concurrent.atomic.AtomicInteger();
    /** 이 번호의 파트에 503을 한 번 준다(전송 중단 흉내). */
    public volatile int failAtPart;
    /** complete에 202 VERIFYING을 주고 다음 조회에서 COMPLETED로. */
    public volatile boolean verifyAsync;
    /** storage-info를 404로(옛 위키). */
    public volatile boolean legacyStorageInfo;

    private final Map<String, FakeSession> sessions = new LinkedHashMap<>();
    private final Map<String, Long> attachmentOrigins = new LinkedHashMap<>();
    /** 받은 파트 기록: "uploadId#n". 재개가 받은 파트를 다시 보내지 않는지 본다. */
    public final List<String> partLog = java.util.Collections.synchronizedList(new ArrayList<>());
    public final java.util.concurrent.atomic.AtomicInteger rawUploads = new java.util.concurrent.atomic.AtomicInteger();

    public int sessionsCreated() {
        return sessions.size();
    }

    public List<FakeSession> sessions() {
        return List.copyOf(sessions.values());
    }

    public static final class FakeSession {
        public final String id;
        final String importKey;
        final long pageId;
        final String filename;
        final String contentType;
        final long size;
        final String sha;
        final long partSize;
        final int partCount;
        public final String mode;
        public String status = "OPEN";
        public String failure;
        final Map<Integer, String[]> parts = new LinkedHashMap<>(); // n → {size, sha, etag}
        java.security.MessageDigest running;
        int nextSequential = 1;
        boolean digestValid = true;
        Long attachmentId;
        String attachmentOutcome;
        boolean verifying;

        FakeSession(String id, String importKey, long pageId, String filename, String contentType, long size,
                    String sha, long partSize, String mode) {
            this.id = id;
            this.importKey = importKey;
            this.pageId = pageId;
            this.filename = filename;
            this.contentType = contentType;
            this.size = size;
            this.sha = sha;
            this.partSize = partSize;
            this.partCount = (int) ((size + partSize - 1) / partSize);
            this.mode = mode;
            this.running = sha256();
        }
    }

    private boolean routeUploads(HttpExchange exchange, String method, String[] segments) throws IOException {
        if (segments.length == 1 && segments[0].equals("storage-info") && method.equals("GET")) {
            if (legacyStorageInfo) {
                respondError(exchange, 404, "없는 경로입니다");
                return true;
            }
            boolean presigned = "presigned".equals(uploadMode);
            respond(exchange, 200, "{\"writeBackend\":" + quote(presigned ? "S3" : "LOCAL")
                    + ",\"emulator\":false,\"multipart\":true,\"uploadModes\":"
                    + (presigned ? "[\"presigned\",\"proxy\"]" : "[\"proxy\"]")
                    + ",\"defaultUploadMode\":" + quote(uploadMode)
                    + ",\"uploadModeReason\":\"test\",\"uploadModeCheckedAt\":\"2026-11-23T00:00:00Z\""
                    + ",\"presignOrigin\":" + (presigned ? quote(presignOrigin()) : "null")
                    + ",\"presignTtlSeconds\":900,\"maxAttachmentBytes\":53687091200"
                    + ",\"rawMaxBytes\":" + rawMaxBytes + ",\"partSizeBytes\":" + partSizeBytes
                    + ",\"minPartSizeBytes\":5242880,\"maxPartSizeBytes\":536870912,\"maxParts\":10000"
                    + ",\"sessionTtlSeconds\":259200,\"importConcurrency\":16,\"revisionKeepCount\":" + revisionKeepCount
                    + ",\"usableBytes\":null}");
            return true;
        }
        if (segments.length == 4 && segments[0].equals("pages") && segments[2].equals("attachments")
                && segments[3].equals("raw") && method.equals("PUT")) {
            uploadRaw(exchange, Long.parseLong(segments[1]));
            return true;
        }
        if (segments.length >= 1 && segments[0].equals("uploads")) {
            if (segments.length == 1 && method.equals("POST")) {
                beginUpload(exchange);
                return true;
            }
            FakeSession session = segments.length >= 2 ? sessions.get(segments[1]) : null;
            if (session == null) {
                respondError(exchange, 404, "업로드 세션을 찾을 수 없습니다");
                return true;
            }
            if (segments.length == 2 && method.equals("GET")) {
                sessionGets.incrementAndGet();
                if (session.verifying) {
                    session.verifying = false;
                    session.status = "COMPLETED";
                }
                respond(exchange, 200, sessionJson(session));
                return true;
            }
            if (segments.length == 3 && segments[2].equals("parts") && method.equals("GET")) {
                if (!"OPEN".equals(session.status)) {
                    respondError(exchange, 409, "열린 세션이 아닙니다");
                    return true;
                }
                List<Integer> numbers = new ArrayList<>();
                for (String n : queryParam(exchange, "numbers").split(",")) {
                    if (!n.isBlank()) {
                        numbers.add(Integer.parseInt(n.trim()));
                    }
                }
                boolean proxy = "proxy".equals(queryParam(exchange, "mode"));
                respond(exchange, 200, "{\"uploadId\":" + quote(session.id) + ",\"targets\":"
                        + targetsJson(session, numbers, proxy) + "}");
                return true;
            }
            if (segments.length == 4 && segments[2].equals("parts") && method.equals("PUT")) {
                receivePart(exchange, session, Integer.parseInt(segments[3]), true);
                return true;
            }
            if (segments.length == 3 && segments[2].equals("complete") && method.equals("POST")) {
                completeUpload(exchange, session);
                return true;
            }
            if (segments.length == 2 && method.equals("DELETE")) {
                session.status = "ABORTED";
                respond(exchange, 204, "");
                return true;
            }
        }
        return false;
    }

    private String presignOrigin() {
        return presignUnreachable ? "http://127.0.0.1:1" : baseUrl();
    }

    /** 가짜 저장소 — presigned 파트 PUT. 위키 비밀이 붙어 오면 거절한다(저장소에 흘리면 안 된다). */
    private void storage(HttpExchange exchange) throws IOException {
        try {
            if (exchange.getRequestHeaders().getFirst("X-Internal-Token") != null) {
                respond(exchange, 400, "");
                return;
            }
            String[] segments = Arrays.stream(exchange.getRequestURI().getPath().split("/"))
                    .filter(s -> !s.isBlank()).toArray(String[]::new);
            FakeSession session = segments.length == 3 ? sessions.get(segments[1]) : null;
            if (session == null || !"OPEN".equals(session.status)) {
                respond(exchange, 404, "<Error><Code>NoSuchUpload</Code></Error>");
                return;
            }
            receivePart(exchange, session, Integer.parseInt(segments[2]), false);
        } catch (RuntimeException e) {
            respondError(exchange, 500, String.valueOf(e.getMessage()));
        } finally {
            exchange.close();
        }
    }

    /** 0이 아니면 raw 업로드를 이 상태로 거부한다(본문은 읽어 버린다) — 첨부 데드레터 시나리오. */
    public volatile int rawFailStatus;

    private void uploadRaw(HttpExchange exchange, long pageId) throws IOException {
        if (rawFailStatus != 0) {
            drain(exchange.getRequestBody(), sha256(), null);
            respondError(exchange, rawFailStatus, "주입된 거부");
            return;
        }
        FakePage page = pages.get(pageId);
        if (page == null) {
            respondError(exchange, 404, "문서를 찾을 수 없습니다: " + pageId);
            return;
        }
        long declared = Long.parseLong(exchange.getRequestHeaders().getFirst("Content-Length"));
        if (declared > rawMaxBytes) {
            respondError(exchange, 413, "raw 상한을 넘습니다");
            return;
        }
        String expected = exchange.getRequestHeaders().getFirst("X-Content-Sha256");
        String filename = decodeFilename(exchange.getRequestHeaders().getFirst("X-Filename"));
        String importKey = exchange.getRequestHeaders().getFirst("X-Import-Key");
        java.security.MessageDigest digest = sha256();
        long size = drain(exchange.getRequestBody(), digest, null);
        String actual = java.util.HexFormat.of().formatHex(digest.digest());
        rawUploads.incrementAndGet();
        if (size != declared || !actual.equals(expected)) {
            respondError(exchange, 422, "무결성 불일치");
            return;
        }
        String[] outcome = new String[1];
        FakeAttachment attachment = register(page, importKey, filename, null, size, actual, outcome);
        respond(exchange, 200, attachmentJson(attachment, outcome[0]));
    }

    private void beginUpload(HttpExchange exchange) throws IOException {
        String importKey = exchange.getRequestHeaders().getFirst("X-Import-Key");
        JsonNode body = readJson(exchange);
        long pageId = body.path("pageId").asLong();
        FakePage page = pages.get(pageId);
        if (page == null) {
            respondError(exchange, 404, "문서를 찾을 수 없습니다: " + pageId);
            return;
        }
        long size = body.path("sizeBytes").asLong();
        String sha = body.path("sha256").asText();
        String filename = body.path("filename").asText();
        FakeAttachment existing = existingAttachment(page, importKey, filename);
        if (existing != null && sha.equals(existing.checksum)) {
            respond(exchange, 200, "{\"uploadId\":null,\"pageId\":" + pageId + ",\"filename\":" + quote(filename)
                    + ",\"sizeBytes\":" + size + ",\"sha256\":" + quote(sha) + ",\"partSizeBytes\":0,\"partCount\":0"
                    + ",\"mode\":\"proxy\",\"status\":\"COMPLETED\",\"receivedParts\":[],\"receivedBytes\":0"
                    + ",\"expiresAt\":null,\"targets\":[],\"attachment\":" + attachmentJson(existing, "UNCHANGED")
                    + ",\"failure\":null}");
            return;
        }
        for (FakeSession open : sessions.values()) {
            if (importKey != null && importKey.equals(open.importKey) && "OPEN".equals(open.status)) {
                if (open.size == size && open.sha.equals(sha)) {
                    respond(exchange, 200, sessionJson(open));
                    return;
                }
                open.status = "ABORTED";
            }
        }
        String requested = nullableText(body, "uploadMode");
        String mode = "proxy".equals(requested) ? "proxy" : uploadMode;
        FakeSession session = new FakeSession(java.util.UUID.randomUUID().toString(), importKey, pageId, filename,
                nullableText(body, "contentType"), size, sha, partSizeBytes, mode);
        sessions.put(session.id, session);
        respond(exchange, 201, sessionJson(session));
    }

    private void receivePart(HttpExchange exchange, FakeSession session, int n, boolean proxy) throws IOException {
        if (!"OPEN".equals(session.status)) {
            respondError(exchange, 409, "열린 세션이 아닙니다");
            return;
        }
        if (goneAtPart != 0 && n == goneAtPart) {
            goneAtPart = 0;
            session.status = "FAILED";
            session.failure = "UPLOAD_GONE: 저장소가 미완료 업로드를 지웠습니다";
            exchange.getRequestBody().readAllBytes();
            respondError(exchange, 409, "업로드가 저장소에서 사라졌습니다(UPLOAD_GONE)");
            return;
        }
        if (busyAtPart != 0 && n == busyAtPart && busyTimes.getAndUpdate(t -> Math.max(0, t - 1)) > 0) {
            exchange.getRequestBody().readAllBytes();
            respondError(exchange, 409, "파트 " + n + "을(를) 다른 요청이 쓰는 중입니다 — 잠시 후 다시 보내세요");
            return;
        }
        if (failAtPart != 0 && n == failAtPart) {
            failAtPart = 0;
            exchange.getRequestBody().readAllBytes();
            respondError(exchange, 503, "잠시 응답할 수 없습니다");
            return;
        }
        long expectedLength = Math.min(session.partSize, session.size - (long) (n - 1) * session.partSize);
        java.security.MessageDigest partDigest = sha256();
        boolean sequential = session.digestValid && n == session.nextSequential && !session.parts.containsKey(n);
        long size = drain(exchange.getRequestBody(), partDigest, sequential ? session.running : null);
        if (size != expectedLength) {
            session.digestValid = false;
            respondError(exchange, 400, "파트 길이가 다릅니다");
            return;
        }
        String partSha = java.util.HexFormat.of().formatHex(partDigest.digest());
        if (proxy) {
            String header = exchange.getRequestHeaders().getFirst("X-Part-Sha256");
            if (!partSha.equals(header)) {
                session.digestValid = false;
                respondError(exchange, 422, "파트 sha256이 다릅니다");
                return;
            }
        }
        if (sequential) {
            session.nextSequential++;
        } else {
            session.digestValid = false;
        }
        String etag = "\"" + partSha.substring(0, 16) + "\"";
        session.parts.put(n, new String[]{String.valueOf(size), partSha, etag});
        partLog.add(session.id + "#" + n);
        long received = session.parts.values().stream().mapToLong(p -> Long.parseLong(p[0])).sum();
        if (proxy) {
            respond(exchange, 200, "{\"uploadId\":" + quote(session.id) + ",\"partNumber\":" + n + ",\"sizeBytes\":"
                    + size + ",\"sha256\":" + quote(partSha) + ",\"etag\":" + quote(etag) + ",\"receivedBytes\":"
                    + received + "}");
        } else {
            exchange.getResponseHeaders().add("ETag", etag);
            exchange.sendResponseHeaders(200, -1);
        }
    }

    private void completeUpload(HttpExchange exchange, FakeSession session) throws IOException {
        JsonNode body = readJson(exchange);
        if ("COMPLETED".equals(session.status)) {
            respond(exchange, 200, sessionJson(session));
            return;
        }
        if (!"OPEN".equals(session.status)) {
            respondError(exchange, 409, "열린 세션이 아닙니다");
            return;
        }
        List<Integer> missing = new ArrayList<>();
        for (int n = 1; n <= session.partCount; n++) {
            if (!session.parts.containsKey(n)) {
                missing.add(n);
            }
        }
        if (!missing.isEmpty()) {
            respondError(exchange, 409, "업로드되지 않은 파트가 있습니다: " + missing);
            return;
        }
        for (JsonNode part : body.path("parts")) {
            String[] stored = session.parts.get(part.path("partNumber").asInt());
            String etag = nullableText(part, "etag");
            String sha = nullableText(part, "sha256");
            if (stored == null
                    || ("presigned".equals(session.mode) && etag != null && !etag.equals(stored[2]))
                    || ("proxy".equals(session.mode) && sha != null && !sha.equals(stored[1]))) {
                respondError(exchange, 422, "파트 기록이 다릅니다");
                return;
            }
        }
        String total = session.digestValid && session.nextSequential == session.partCount + 1
                ? java.util.HexFormat.of().formatHex(session.running.digest()) : session.sha; // 재읽기 검증 흉내
        if (!total.equals(session.sha)) {
            session.status = "FAILED";
            session.failure = "전체 sha256 불일치";
            respondError(exchange, 422, "전체 sha256이 다릅니다");
            return;
        }
        FakePage page = pages.get(session.pageId);
        String[] outcome = new String[1];
        FakeAttachment attachment = register(page, session.importKey, session.filename, session.contentType,
                session.size, session.sha, outcome);
        session.attachmentId = attachment.id;
        session.attachmentOutcome = outcome[0];
        if (verifyAsync) {
            session.status = "VERIFYING";
            session.verifying = true;
            respond(exchange, 202, sessionJson(session));
            return;
        }
        session.status = "COMPLETED";
        respond(exchange, 200, sessionJson(session));
    }

    private FakeAttachment existingAttachment(FakePage page, String importKey, String filename) {
        Long byKey = importKey == null ? null : attachmentOrigins.get(importKey);
        if (byKey != null) {
            FakeAttachment found = page.attachments.stream().filter(a -> a.id == byKey).findFirst().orElse(null);
            if (found != null) {
                return found;
            }
        }
        return page.attachments.stream().filter(a -> a.filename.equals(filename)).findFirst().orElse(null);
    }

    /** E-2.2 판정: 키가 가리키는 첨부 → 같은 파일명 → 새로. */
    private FakeAttachment register(FakePage page, String importKey, String filename, String contentType, long size,
                                    String sha, String[] outcome) {
        FakeAttachment existing = existingAttachment(page, importKey, filename);
        FakeAttachment attachment;
        if (existing == null) {
            attachment = new FakeAttachment(attachmentIds.incrementAndGet(), filename,
                    contentType == null ? "application/octet-stream" : contentType, size, sha);
            page.attachments.add(attachment);
            outcome[0] = "CREATED";
        } else if (sha.equals(existing.checksum)) {
            attachment = existing;
            outcome[0] = "UNCHANGED";
        } else {
            existing.version++;
            existing.size = size;
            existing.checksum = sha;
            attachment = existing;
            outcome[0] = "NEW_VERSION";
        }
        if (importKey != null) {
            attachmentOrigins.put(importKey, attachment.id);
        }
        return attachment;
    }

    private String attachmentJson(FakeAttachment attachment, String outcome) {
        return "{\"attachmentId\":" + attachment.id
                + ",\"inlineUrl\":\"/api/wiki/attachments/" + attachment.id + "/inline\""
                + ",\"downloadUrl\":\"/api/wiki/attachments/" + attachment.id + "\""
                + ",\"outcome\":" + quote(outcome) + ",\"sizeBytes\":" + attachment.size
                + ",\"sha256\":" + quote(attachment.checksum) + "}";
    }

    private String sessionJson(FakeSession s) {
        StringBuilder received = new StringBuilder("[");
        long bytes = 0;
        for (Map.Entry<Integer, String[]> e : s.parts.entrySet()) {
            received.append(received.length() > 1 ? "," : "").append(e.getKey());
            bytes += Long.parseLong(e.getValue()[0]);
        }
        received.append("]");
        List<Integer> pending = new ArrayList<>();
        for (int n = 1; n <= s.partCount && pending.size() < 100; n++) {
            if (!s.parts.containsKey(n)) {
                pending.add(n);
            }
        }
        String attachment = "null";
        if ("COMPLETED".equals(s.status) && s.attachmentId != null) {
            FakeAttachment a = pages.get(s.pageId).attachments.stream().filter(x -> x.id == s.attachmentId)
                    .findFirst().orElseThrow();
            attachment = attachmentJson(a, s.attachmentOutcome);
        }
        return "{\"uploadId\":" + quote(s.id) + ",\"pageId\":" + s.pageId + ",\"filename\":" + quote(s.filename)
                + ",\"sizeBytes\":" + s.size + ",\"sha256\":" + quote(s.sha) + ",\"partSizeBytes\":" + s.partSize
                + ",\"partCount\":" + s.partCount + ",\"mode\":" + quote(s.mode) + ",\"status\":" + quote(s.status)
                + ",\"receivedParts\":" + received + ",\"receivedBytes\":" + bytes
                + ",\"expiresAt\":\"2099-01-01T00:00:00Z\",\"targets\":"
                + ("OPEN".equals(s.status) ? targetsJson(s, pending, false) : "[]")
                + ",\"attachment\":" + attachment + ",\"failure\":" + quote(s.failure) + "}";
    }

    private String targetsJson(FakeSession s, List<Integer> numbers, boolean forceProxy) {
        StringBuilder out = new StringBuilder("[");
        for (Integer n : numbers) {
            out.append(out.length() > 1 ? "," : "");
            if ("presigned".equals(s.mode) && !forceProxy) {
                out.append("{\"partNumber\":").append(n).append(",\"method\":\"PUT\",\"url\":")
                        .append(quote(presignOrigin() + "/__storage/" + s.id + "/" + n))
                        .append(",\"headers\":{},\"expiresAt\":\"2099-01-01T00:00:00Z\"}");
            } else {
                out.append("{\"partNumber\":").append(n).append(",\"method\":\"PUT\",\"url\":")
                        .append(quote(PREFIX + "/uploads/" + s.id + "/parts/" + n))
                        .append(",\"headers\":{\"Content-Type\":\"application/octet-stream\"},\"expiresAt\":null}");
            }
        }
        return out.append("]").toString();
    }

    private static long drain(java.io.InputStream in, java.security.MessageDigest digest,
                              java.security.MessageDigest second) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        int n;
        while ((n = in.read(buffer)) > 0) {
            digest.update(buffer, 0, n);
            if (second != null) {
                second.update(buffer, 0, n);
            }
            total += n;
        }
        return total;
    }

    private static String decodeFilename(String header) {
        if (header == null) {
            return "file";
        }
        if (header.startsWith("UTF-8''")) {
            return URLDecoder.decode(header.substring(7), StandardCharsets.UTF_8);
        }
        return header;
    }

    private static java.security.MessageDigest sha256() {
        try {
            return java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }


    // -- W3 계약(E-2.5~E-2.8, E-2.13, E-2.14) -------------------------------------------

    private final Map<String, Long> commentOrigins = new LinkedHashMap<>();
    private final Map<String, Long> spaceKeys = new LinkedHashMap<>();
    /** 색인 보류 헤더가 붙은 쓰기 수 / 안 붙은 쓰기 수. */
    public final java.util.concurrent.atomic.AtomicInteger deferredWrites = new java.util.concurrent.atomic.AtomicInteger();
    public final java.util.concurrent.atomic.AtomicInteger indexedWrites = new java.util.concurrent.atomic.AtomicInteger();
    public final List<Long> reindexRequests = java.util.Collections.synchronizedList(new ArrayList<>());
    public final java.util.concurrent.atomic.AtomicInteger existsCalls = new java.util.concurrent.atomic.AtomicInteger();
    public final java.util.concurrent.atomic.AtomicInteger revisionBatches = new java.util.concurrent.atomic.AtomicInteger();
    public final java.util.concurrent.atomic.AtomicInteger commentBatches = new java.util.concurrent.atomic.AtomicInteger();

    /** 사람이 문서를 휴지통에 보낸 상황(델타 시나리오). */
    public void trash(long pageId) {
        page(pageId).trashed = true;
    }

    /** 사람이 휴지통에서 복원한 상황. */
    public void restore(long pageId) {
        page(pageId).trashed = false;
    }

    private void countWrite(HttpExchange exchange, String method) {
        if (method.equals("GET")) {
            return;
        }
        if ("true".equals(exchange.getRequestHeaders().getFirst("X-Import-Defer-Indexing"))) {
            deferredWrites.incrementAndGet();
        } else {
            indexedWrites.incrementAndGet();
        }
    }

    private boolean routeW3(HttpExchange exchange, String method, String[] segments) throws IOException {
        if (segments.length == 1 && segments[0].equals("pages:exists") && method.equals("POST")) {
            existsCalls.incrementAndGet();
            JsonNode body = readJson(exchange);
            List<String> existing = new ArrayList<>();
            for (JsonNode id : body.path("ids")) {
                FakePage page = pages.get(id.asLong());
                if (page != null && !page.trashed) {
                    existing.add(String.valueOf(page.id));
                }
            }
            List<String> byKey = new ArrayList<>();
            for (JsonNode key : body.path("importKeys")) {
                pages.values().stream().filter(p -> key.asText().equals(p.importKey) && !p.trashed).findFirst()
                        .ifPresent(p -> byKey.add(quote(key.asText()) + ":" + p.id));
            }
            respond(exchange, 200, "{\"existing\":[" + String.join(",", existing) + "],\"byImportKey\":{"
                    + String.join(",", byKey) + "}}");
            return true;
        }
        if (segments.length == 3 && segments[0].equals("pages") && segments[2].equals("revisions:batch")
                && method.equals("POST")) {
            revisionBatches.incrementAndGet();
            FakePage page = pages.get(Long.parseLong(segments[1]));
            if (page == null) {
                respondError(exchange, 404, "문서를 찾을 수 없습니다");
                return true;
            }
            JsonNode body = readJson(exchange);
            List<String> results = new ArrayList<>();
            for (JsonNode r : body.path("revisions")) {
                int position = r.path("position").asInt();
                if (position < 1 || position > page.historySlots) {
                    respondError(exchange, 400, "position이 범위를 벗어났습니다");
                    return true;
                }
                boolean exists = page.revisions.stream().anyMatch(x -> x.version == position);
                if (!exists) {
                    page.revisions.add(new FakeRevision(position, r.hasNonNull("title") ? r.get("title").asText()
                            : page.title, r.path("content").asText(""), nullableText(r, "editorName"),
                            nullableText(r, "changeNote"), instantOrNull(nullableText(r, "savedAt"))));
                    page.revisions.sort(Comparator.comparingInt(x -> x.version));
                }
                results.add("{\"position\":" + position + ",\"outcome\":" + quote(exists ? "EXISTING" : "CREATED") + "}");
            }
            respond(exchange, 200, "{\"pageId\":" + page.id + ",\"results\":[" + String.join(",", results) + "]}");
            return true;
        }
        if (segments.length == 3 && segments[0].equals("pages") && segments[2].equals("comments:batch")
                && method.equals("POST")) {
            commentBatches.incrementAndGet();
            long pageId = Long.parseLong(segments[1]);
            if (!pages.containsKey(pageId)) {
                respondError(exchange, 404, "문서를 찾을 수 없습니다");
                return true;
            }
            JsonNode body = readJson(exchange);
            List<String> results = new ArrayList<>();
            for (JsonNode c : body.path("comments")) {
                String key = c.path("importKey").asText();
                Long known = commentOrigins.get(key);
                String outcome;
                Long commentId;
                if (known != null) {
                    commentId = known;
                    outcome = comments.containsKey(known) ? "EXISTING" : "DELETED";
                } else {
                    Long parent = nullableLong(c, "parentCommentId");
                    String parentKey = nullableText(c, "parentImportKey");
                    if (parentKey != null) {
                        parent = commentOrigins.get(parentKey);
                    }
                    if (parentKey != null && parent == null) {
                        results.add("{\"importKey\":" + quote(key) + ",\"commentId\":null,\"outcome\":\"PARENT_NOT_FOUND\"}");
                        continue;
                    }
                    commentId = commentIds.incrementAndGet();
                    Long author = nullableLong(c, "authorId");
                    comments.put(commentId, new FakeComment(commentId, pageId, parent,
                            author == null ? lastActorId : author, author == null ? nullableText(c, "authorName") : null,
                            c.path("body").asText(""), Instant.parse(c.path("createdAt").asText())));
                    commentOrigins.put(key, commentId);
                    outcome = "CREATED";
                }
                results.add("{\"importKey\":" + quote(key) + ",\"commentId\":" + commentId + ",\"outcome\":"
                        + quote(outcome) + "}");
            }
            respond(exchange, 200, "{\"pageId\":" + pageId + ",\"results\":[" + String.join(",", results) + "]}");
            return true;
        }
        if (segments.length == 3 && segments[0].equals("pages") && segments[2].equals("attachments")
                && method.equals("GET")) {
            FakePage page = pages.get(Long.parseLong(segments[1]));
            if (page == null) {
                respondError(exchange, 404, "문서를 찾을 수 없습니다");
                return true;
            }
            long after = Long.parseLong(queryParam(exchange, "after").isBlank() ? "0" : queryParam(exchange, "after"));
            int limit = Integer.parseInt(queryParam(exchange, "limit").isBlank() ? "200" : queryParam(exchange, "limit"));
            List<FakeAttachment> rows = page.attachments.stream().filter(a -> a.id > after)
                    .sorted(Comparator.comparingLong(a -> a.id)).limit(limit).toList();
            List<String> out = new ArrayList<>();
            for (FakeAttachment a : rows) {
                out.add("{\"id\":" + a.id + ",\"filename\":" + quote(a.filename) + ",\"checksum\":" + quote(a.checksum)
                        + ",\"sizeBytes\":" + a.size + ",\"contentType\":" + quote(a.contentType) + "}");
            }
            Long next = rows.size() == limit ? rows.get(rows.size() - 1).id : null;
            respond(exchange, 200, "{\"attachments\":[" + String.join(",", out) + "],\"nextAfter\":" + next + "}");
            return true;
        }
        if (segments.length == 3 && segments[0].equals("pages") && segments[2].equals("trash") && method.equals("POST")) {
            FakePage page = pages.get(Long.parseLong(segments[1]));
            if (page == null) {
                respondError(exchange, 404, "문서를 찾을 수 없습니다");
                return true;
            }
            JsonNode body = readJson(exchange);
            String expected = nullableText(body, "expectedImportKey");
            if (page.importKey == null || (expected != null && !expected.equals(page.importKey))) {
                respondError(exchange, 409, "이관 문서가 아니거나 키가 다릅니다");
                return true;
            }
            if (page.trashed) {
                respond(exchange, 200, "{\"pageId\":" + page.id + ",\"outcome\":\"ALREADY_TRASHED\",\"trashedIds\":[],\"promotedIds\":[]}");
                return true;
            }
            page.trashed = true;
            List<String> promoted = new ArrayList<>();
            for (FakePage child : pages.values()) {
                if (page.id == (child.parentId == null ? -1 : child.parentId)) {
                    child.parentId = page.parentId;
                    promoted.add(String.valueOf(child.id));
                }
            }
            respond(exchange, 200, "{\"pageId\":" + page.id + ",\"outcome\":\"TRASHED\",\"trashedIds\":[" + page.id
                    + "],\"promotedIds\":[" + String.join(",", promoted) + "]}");
            return true;
        }
        if (segments.length == 1 && segments[0].equals("spaces") && method.equals("POST")) {
            JsonNode body = readJson(exchange);
            String key = body.path("key").asText();
            Long existing = spaceKeys.get(key);
            if (existing != null) {
                respond(exchange, 200, "{\"spaceId\":" + existing + ",\"key\":" + quote(key) + ",\"name\":"
                        + quote(spaces.get(existing).name()) + ",\"outcome\":\"EXISTING\",\"adminGranted\":false}");
                return true;
            }
            long id = putSpace(body.path("name").asText(key));
            spaceKeys.put(key, id);
            respond(exchange, 201, "{\"spaceId\":" + id + ",\"key\":" + quote(key) + ",\"name\":"
                    + quote(body.path("name").asText(key)) + ",\"outcome\":\"CREATED\",\"adminGranted\":true}");
            return true;
        }
        if (segments.length == 3 && segments[0].equals("spaces")) {
            long spaceId = Long.parseLong(segments[1]);
            if (!spaces.containsKey(spaceId)) {
                respondError(exchange, 404, "스페이스를 찾을 수 없습니다");
                return true;
            }
            List<FakePage> live = pages.values().stream().filter(p -> p.spaceId == spaceId && !p.trashed).toList();
            switch (segments[2]) {
                case "stats" -> {
                    long attachments = live.stream().mapToLong(p -> p.attachments.size()).sum();
                    long bytes = live.stream().flatMap(p -> p.attachments.stream()).mapToLong(a -> a.size).sum();
                    long commentCount = comments.values().stream()
                            .filter(c -> live.stream().anyMatch(p -> p.id == c.pageId())).count();
                    long revisions = live.stream().mapToLong(p -> p.revisions.size()).sum();
                    respond(exchange, 200, "{\"spaceId\":" + spaceId + ",\"pageCount\":" + live.size()
                            + ",\"importedPageCount\":" + live.stream().filter(p -> p.importKey != null).count()
                            + ",\"attachmentCount\":" + attachments + ",\"attachmentBytes\":" + bytes
                            + ",\"commentCount\":" + commentCount + ",\"revisionCount\":" + revisions
                            + ",\"openUploadSessions\":0}");
                    return true;
                }
                case "reindex" -> {
                    reindexRequests.add(spaceId);
                    respond(exchange, 202, "{\"spaceId\":" + spaceId + ",\"pageCount\":" + live.size()
                            + ",\"attachmentCount\":0,\"status\":\"QUEUED\"}");
                    return true;
                }
                case "imported-pages" -> {
                    long after = Long.parseLong(queryParam(exchange, "after").isBlank() ? "0" : queryParam(exchange, "after"));
                    int limit = Integer.parseInt(queryParam(exchange, "limit").isBlank() ? "500" : queryParam(exchange, "limit"));
                    List<FakePage> rows = live.stream().filter(p -> p.importKey != null && p.id > after)
                            .sorted(Comparator.comparingLong(p -> p.id)).limit(limit).toList();
                    List<String> out = new ArrayList<>();
                    for (FakePage p : rows) {
                        out.add("{\"pageId\":" + p.id + ",\"importKey\":" + quote(p.importKey) + ",\"parentId\":"
                                + p.parentId + ",\"title\":" + quote(p.title) + ",\"type\":" + quote(p.type)
                                + ",\"version\":" + p.version + ",\"updatedAt\":" + quote(String.valueOf(p.updatedAt)) + "}");
                    }
                    Long next = rows.size() == limit ? rows.get(rows.size() - 1).id : null;
                    respond(exchange, 200, "{\"pages\":[" + String.join(",", out) + "],\"nextAfter\":" + next + "}");
                    return true;
                }
                case "imported-attachments" -> {
                    // (첨부 id, 원장 id) 쌍 커서(E-2.14) — 한 첨부에 키가 여럿이면 행도 여럿.
                    long after = Long.parseLong(queryParam(exchange, "after").isBlank() ? "0" : queryParam(exchange, "after"));
                    long afterOrigin = Long.parseLong(queryParam(exchange, "afterOrigin").isBlank() ? "0"
                            : queryParam(exchange, "afterOrigin"));
                    int limit = Integer.parseInt(queryParam(exchange, "limit").isBlank() ? "500" : queryParam(exchange, "limit"));
                    Map<Long, FakeAttachment> byId = new java.util.HashMap<>();
                    Map<Long, Long> pageOf = new java.util.HashMap<>();
                    for (FakePage p : live) {
                        for (FakeAttachment a : p.attachments) {
                            byId.put(a.id, a);
                            pageOf.put(a.id, p.id);
                        }
                    }
                    List<Object[]> rows = new ArrayList<>(); // {attId, originId, key}
                    attachmentOrigins.forEach((key, attId) -> {
                        if (byId.containsKey(attId)) {
                            rows.add(new Object[]{attId, originIdOf(key), key});
                        }
                    });
                    rows.removeIf(r -> (long) r[0] < after || ((long) r[0] == after && (long) r[1] <= afterOrigin));
                    rows.sort(Comparator.<Object[]>comparingLong(r -> (long) r[0]).thenComparingLong(r -> (long) r[1]));
                    List<Object[]> window = rows.subList(0, Math.min(limit, rows.size()));
                    List<String> out = new ArrayList<>();
                    for (Object[] r : window) {
                        FakeAttachment a = byId.get((long) r[0]);
                        out.add("{\"attachmentId\":" + r[0] + ",\"pageId\":" + pageOf.get((long) r[0]) + ",\"importKey\":"
                                + quote((String) r[2]) + ",\"filename\":" + quote(a.filename) + ",\"sizeBytes\":" + a.size
                                + ",\"sha256\":" + quote(a.checksum) + "}");
                    }
                    boolean more = window.size() == limit && rows.size() > limit;
                    String next = more ? String.valueOf(window.get(window.size() - 1)[0]) : "null";
                    String nextOrigin = more ? String.valueOf(window.get(window.size() - 1)[1]) : "null";
                    respond(exchange, 200, "{\"attachments\":[" + String.join(",", out) + "],\"nextAfter\":" + next
                            + ",\"nextAfterOrigin\":" + nextOrigin + "}");
                    return true;
                }
                default -> {
                    return false;
                }
            }
        }
        return false;
    }

    // -- 저장된 것들 -------------------------------------------------

    public record FakeSpace(long id, String name) {
    }

    public static class FakePage {
        public final long id;
        public final long spaceId;
        public Long parentId;
        public String type;
        public String title;
        public String content;
        public Instant createdAt;
        public Instant updatedAt;
        public Long authorId;
        public String importedAuthorName;
        public String importedSourceUrl;
        public long sortOrder;
        public int version;
        public final LinkedHashSet<String> labels = new LinkedHashSet<>();
        public final List<FakeRevision> revisions = new ArrayList<>();
        public final List<FakeAttachment> attachments = new ArrayList<>();
        public final List<FakePrincipal> viewRestrictions = new ArrayList<>();
        public final List<FakePrincipal> editRestrictions = new ArrayList<>();
        public String importKey;
        public boolean trashed;
        public int historySlots;

        FakePage(long id, long spaceId, Long parentId, String type, String title, String content) {
            this.id = id;
            this.spaceId = spaceId;
            this.parentId = parentId;
            this.type = type;
            this.title = title;
            this.content = content;
            this.version = 1;
        }

        public Optional<FakeAttachment> attachment(String filename) {
            return attachments.stream().filter(file -> file.filename.equals(filename)).findFirst();
        }
    }

    public static class FakeRevision {
        public final int version;
        public final String title;
        public String content;
        public final String editorName;
        public final String changeNote;
        public final Instant savedAt;

        FakeRevision(int version, String title, String content, String editorName, String changeNote,
                     Instant savedAt) {
            this.version = version;
            this.title = title;
            this.content = content;
            this.editorName = editorName;
            this.changeNote = changeNote;
            this.savedAt = savedAt;
        }
    }

    public static class FakeAttachment {
        public final long id;
        public final String filename;
        public String contentType;
        public long size;
        public String checksum;
        public int version = 1;

        FakeAttachment(long id, String filename, String contentType, long size, String checksum) {
            this.id = id;
            this.filename = filename;
            this.contentType = contentType;
            this.size = size;
            this.checksum = checksum;
        }
    }

    public record FakePrincipal(String type, long id) {
    }

    public record FakeComment(long id, long pageId, Long parentId, Long authorId, String authorName,
                              String body, Instant createdAt) {
    }

    /**
     * 아주 작은 multipart 파서 — 우리 클라이언트가 보내는 형태(텍스트 필드 여럿 + 파일 하나)만
     * 읽는다. 진짜 파서를 쓰지 않는 이유는 이 테스트가 검증하려는 것이 "우리가 올바른 multipart를
     * 만드는가"이기 때문이다. 여기서 관대하게 읽으면 그 검증이 없어진다.
     */
    private static final class Multipart {
        private final Map<String, String> fields = new LinkedHashMap<>();
        private byte[] file;

        String field(String name) {
            return fields.get(name);
        }

        static Multipart parse(HttpExchange exchange) throws IOException {
            String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            if (contentType == null || !contentType.startsWith("multipart/form-data")) {
                throw new AssertionError("multipart가 아니다: " + contentType);
            }
            int marker = contentType.indexOf("boundary=");
            if (marker < 0) {
                throw new AssertionError("boundary가 없다");
            }
            byte[] body = exchange.getRequestBody().readAllBytes();
            byte[] delimiter = ("--" + contentType.substring(marker + "boundary=".length()).trim())
                    .getBytes(StandardCharsets.UTF_8);

            Multipart parsed = new Multipart();
            for (int[] range : split(body, delimiter)) {
                int start = range[0];
                int end = range[1];
                int headerEnd = indexOf(body, "\r\n\r\n".getBytes(StandardCharsets.US_ASCII), start);
                if (headerEnd < 0 || headerEnd > end) {
                    continue;
                }
                String headers = new String(body, start, headerEnd - start, StandardCharsets.UTF_8);
                int contentStart = headerEnd + 4;
                int contentEnd = Math.max(contentStart, end - 2);   // 마지막 CRLF는 구분자의 것이다
                String name = valueOf(headers, "name=\"");
                if (name == null) {
                    continue;
                }
                if (headers.contains("filename=\"")) {
                    parsed.file = Arrays.copyOfRange(body, contentStart, contentEnd);
                } else {
                    parsed.fields.put(name,
                            new String(body, contentStart, contentEnd - contentStart, StandardCharsets.UTF_8));
                }
            }
            return parsed;
        }

        private static List<int[]> split(byte[] body, byte[] delimiter) {
            List<int[]> ranges = new ArrayList<>();
            int cursor = indexOf(body, delimiter, 0);
            while (cursor >= 0) {
                int partStart = cursor + delimiter.length;
                if (partStart + 2 <= body.length && body[partStart] == '-' && body[partStart + 1] == '-') {
                    break;   // 종료 구분자
                }
                partStart += 2;   // 구분자 뒤의 CRLF
                int next = indexOf(body, delimiter, partStart);
                if (next < 0) {
                    break;
                }
                ranges.add(new int[]{partStart, next});
                cursor = next;
            }
            return ranges;
        }

        private static int indexOf(byte[] haystack, byte[] needle, int from) {
            outer:
            for (int index = from; index <= haystack.length - needle.length; index++) {
                for (int offset = 0; offset < needle.length; offset++) {
                    if (haystack[index + offset] != needle[offset]) {
                        continue outer;
                    }
                }
                return index;
            }
            return -1;
        }

        private static String valueOf(String headers, String key) {
            int start = headers.indexOf(key);
            if (start < 0) {
                return null;
            }
            int from = start + key.length();
            int end = headers.indexOf('"', from);
            return end < 0 ? null : headers.substring(from, end);
        }
    }
}
