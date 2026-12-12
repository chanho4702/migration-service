package com.platform.migrationservice.jira;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.Executors;

/**
 * 실제 HTTP로 뜨는 가짜 WorkTrack 내부 import API. 계약은 alm-backend와 같은 픽스처에서 읽는다 —
 * 요청 본문의 필드 이름이 픽스처와 하나라도 다르면 400, 응답은 픽스처에 값만 갈아 끼운다.
 * 그래서 한쪽이 필드를 바꾸면 이 테스트가 깨진다.
 */
class FakeAlmImportServer {

    static final String TOKEN = "alm-import-token";
    static final String PREFIX = "/internal/alm/import/projects/7";
    static final ObjectMapper JSON = new ObjectMapper();

    final Map<String, ObjectNode> issues = new LinkedHashMap<>();
    final Map<String, ObjectNode> comments = new LinkedHashMap<>();
    final Map<String, ObjectNode> worklogs = new LinkedHashMap<>();
    final Map<String, ObjectNode> attachments = new LinkedHashMap<>();
    final Map<String, byte[]> contents = new LinkedHashMap<>();
    final Map<String, String> parents = new LinkedHashMap<>();
    final Map<String, ObjectNode> links = new LinkedHashMap<>();
    final Map<String, List<Long>> watchers = new LinkedHashMap<>();
    final List<JsonNode> completions = new ArrayList<>();
    /** 이관이 아닌 이슈가 이미 차지한 번호. */
    final TreeSet<Long> occupied = new TreeSet<>();
    final List<String> writes = Collections.synchronizedList(new ArrayList<>());
    /** 다음 쓰기가 끝난 뒤(응답 전) 부른다 — 그 순간에 끊긴 것을 흉내 낸다. */
    volatile java.util.function.Consumer<String> afterWrite;
    volatile boolean down;
    volatile String key = "DEMO";
    volatile Long storageFreeBytes = 1_000_000L;
    /** 에픽이 쓸 수 있는 상태. 다른 타입은 셋 다 쓴다. */
    volatile List<String> epicStatuses = List.of("todo", "doing", "done");
    /** 프로젝트 정보를 읽힌 수와, 읽힌 직후(응답 전) 한 번 부르는 일. */
    final java.util.concurrent.atomic.AtomicInteger projectReads = new java.util.concurrent.atomic.AtomicInteger();
    volatile Runnable onProject;
    private long nextId = 100;
    private final HttpServer server;

    FakeAlmImportServer() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.setExecutor(Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory()));
        server.createContext("/", this::handle);
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void reset() {
        List.of(issues, comments, worklogs, attachments, contents, parents, links, watchers).forEach(Map::clear);
        completions.clear();
        occupied.clear();
        writes.clear();
        afterWrite = null;
        down = false;
        key = "DEMO";
        storageFreeBytes = 1_000_000L;
        epicStatuses = List.of("todo", "doing", "done");
        projectReads.set(0);
        onProject = null;
    }

    static JsonNode fixture(String name) {
        try (InputStream in = FakeAlmImportServer.class.getResourceAsStream("/fixtures/alm-import-api/" + name + ".json")) {
            return JSON.readTree(in);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    ObjectNode issue(int number) {
        return issues.values().stream().filter(i -> i.get("number").asInt() == number).findFirst().orElse(null);
    }

    private synchronized void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            Headers headers = exchange.getRequestHeaders();
            if (!TOKEN.equals(headers.getFirst("X-Internal-Token"))) {
                send(exchange, 403, fixture("error-403"));
                return;
            }
            if (down) {
                send(exchange, 503, error("점검 중"));
                return;
            }
            if (!path.startsWith(PREFIX)) {
                send(exchange, 404, error("프로젝트를 찾을 수 없습니다: " + path));
                return;
            }
            String rest = path.substring(PREFIX.length());
            byte[] body = exchange.getRequestBody().readAllBytes();
            if (rest.matches("/issues/\\d+/attachments")) {
                attachment(exchange, rest, body);
                return;
            }
            JsonNode json = body.length == 0 ? null : JSON.readTree(body);
            String mismatch = json == null ? null : mismatch(json, fixture(requestFixture(rest)), "");
            if (mismatch != null) {
                send(exchange, 400, error("계약과 다른 본문입니다: " + mismatch));
                return;
            }
            if (method.equals("PUT") && (headers.getFirst("X-Import-Source") == null || headers.getFirst("X-Import-Source").isBlank())) {
                send(exchange, 400, error("X-Import-Source가 필요합니다"));
                return;
            }
            JsonNode answer = switch (rest) {
                case "" -> project();
                case "/issue-keys" -> keys(json);
                case "/issues" -> putIssue(exchange, headers, json);
                case "/attachments/lookup" -> lookup(json);
                case "/relations" -> relations(json);
                case "/stats" -> stats();
                case "/complete" -> {
                    completions.add(json);
                    exchange.sendResponseHeaders(204, -1);
                    yield null;
                }
                default -> items(rest, json, headers);
            };
            if (answer != null) {
                wrote(method + " " + rest);
                send(exchange, 200, answer);
            } else if (rest.endsWith("/watchers")) {
                exchange.sendResponseHeaders(204, -1);
            }
        }
    }

    private void wrote(String what) {
        if (!what.startsWith("PUT")) {
            return;
        }
        writes.add(what);
        java.util.function.Consumer<String> hook = afterWrite;
        if (hook != null) {
            hook.accept(what);
        }
    }

    private static String requestFixture(String rest) {
        return switch (rest) {
            case "/issue-keys" -> "key-check-request";
            case "/issues" -> "issue-request";
            case "/attachments/lookup" -> "attachment-lookup-request";
            case "/relations" -> "relations-request";
            case "/complete" -> "complete-request";
            default -> rest.substring(rest.lastIndexOf('/') + 1) + "-request";
        };
    }

    /** 필드 이름과 값의 종류(글자·수·참거짓·묶음)가 픽스처와 같은가. null은 어느 자리에나 올 수 있다. */
    static String mismatch(JsonNode actual, JsonNode expected, String at) {
        if (actual.isNull() || expected.isNull()) {
            return null;
        }
        if (actual.isObject() && expected.isObject()) {
            TreeSet<String> have = new TreeSet<>();
            TreeSet<String> want = new TreeSet<>();
            actual.fieldNames().forEachRemaining(have::add);
            expected.fieldNames().forEachRemaining(want::add);
            if (!have.equals(want)) {
                return at + have + " != " + want;
            }
            for (String name : have) {
                String inner = mismatch(actual.get(name), expected.get(name), at + "." + name);
                if (inner != null) {
                    return inner;
                }
            }
            return null;
        }
        if (actual.isArray() && expected.isArray()) {
            for (JsonNode item : actual) {
                String inner = mismatch(item, expected.get(0), at + "[]");
                if (inner != null) {
                    return inner;
                }
            }
            return null;
        }
        boolean same = actual.isTextual() && expected.isTextual() || actual.isNumber() && expected.isNumber()
                || actual.isBoolean() && expected.isBoolean();
        return same ? null : at + " " + actual.getNodeType() + " != " + expected.getNodeType();
    }

    private ObjectNode project() {
        projectReads.incrementAndGet();
        Runnable hook = onProject;
        onProject = null;
        if (hook != null) {
            hook.run();
        }
        ObjectNode project = fixture("project-response").deepCopy();
        project.put("storageFreeBytes", storageFreeBytes);
        ObjectNode workflows = project.putObject("statusIdsByType");
        for (String type : List.of("task", "subtask", "epic")) {
            ArrayNode allowed = workflows.putArray(type);
            (type.equals("epic") ? epicStatuses : List.of("todo", "doing", "done")).forEach(allowed::add);
        }
        long last = Math.max(occupied.isEmpty() ? 0 : occupied.last(),
                issues.values().stream().mapToLong(i -> i.get("number").asLong()).max().orElse(0));
        project.put("key", key).put("lastIssueNumber", last).put("issueCount", issues.size() + occupied.size());
        ArrayNode types = project.putArray("types");
        named(types, "task", "작업");
        named(types, "epic", "에픽");
        named(types, "subtask", "하위 작업");
        ArrayNode statuses = project.putArray("statuses");
        named(statuses, "todo", "할 일").put("kind", "new");
        named(statuses, "doing", "진행 중").put("kind", "active");
        named(statuses, "done", "완료").put("kind", "complete");
        ArrayNode priorities = project.putArray("priorities");
        named(priorities, "high", "높음");
        named(priorities, "medium", "보통");
        return project;
    }

    private static ObjectNode named(ArrayNode to, String id, String name) {
        return to.addObject().put("id", id).put("name", name);
    }

    private ObjectNode keys(JsonNode request) {
        ObjectNode answer = JSON.createObjectNode();
        ArrayNode taken = answer.putArray("taken");
        for (JsonNode number : request.get("numbers")) {
            long n = number.asLong();
            issues.forEach((importKey, issue) -> {
                if (issue.get("number").asLong() == n) {
                    taken.addObject().put("number", n).put("key", key + "-" + n).put("importKey", importKey);
                }
            });
            if (occupied.contains(n)) {
                taken.addObject().put("number", n).put("key", key + "-" + n).putNull("importKey");
            }
        }
        answer.putArray("imported");
        return answer;
    }

    private ObjectNode putIssue(HttpExchange exchange, Headers headers, JsonNode request) throws IOException {
        String importKey = headers.getFirst("X-Import-Key");
        ObjectNode before = issues.get(importKey);
        if (before == null && occupied.contains(request.get("number").asLong())) {
            send(exchange, 409, error("이미 있는 이슈 키입니다: " + key + "-" + request.get("number")));
            return null;
        }
        ObjectNode saved = request.deepCopy();
        String outcome = "CREATED";
        if (before != null) {
            saved.put("id", before.get("id").asLong());
            if (request.get("description").isNull()) {
                saved.set("description", before.get("description"));
            }
            outcome = saved.equals(before) ? "UNCHANGED" : "UPDATED";
        } else {
            saved.put("id", nextId++);
        }
        issues.put(importKey, saved);
        ObjectNode answer = fixture("issue-response").deepCopy();
        return answer.put("outcome", outcome).put("issueId", saved.get("id").asLong()).put("key", key + "-" + request.get("number"));
    }

    private ObjectNode items(String rest, JsonNode request, Headers headers) {
        if (rest.endsWith("/watchers")) {
            if (request.get("userIds").size() > 1000) {
                throw new IllegalStateException("감시자는 한 번에 1000명까지다");
            }
            List<Long> ids = watchers.computeIfAbsent(headers.getFirst("X-Import-Key"), k -> new ArrayList<>());
            request.get("userIds").forEach(id -> {
                if (!ids.contains(id.asLong())) {
                    ids.add(id.asLong());
                }
            });
            return null;
        }
        Map<String, ObjectNode> store = rest.endsWith("/comments") ? comments : worklogs;
        ObjectNode answer = JSON.createObjectNode();
        ArrayNode results = answer.putArray("items");
        for (JsonNode item : request.get("items")) {
            String importKey = item.get("importKey").asText();
            ObjectNode before = store.get(importKey);
            ObjectNode saved = item.deepCopy();
            saved.put("id", before == null ? nextId++ : before.get("id").asLong());
            store.put(importKey, saved);
            ObjectNode result = (ObjectNode) fixture("items-response").get("items").get(0).deepCopy();
            results.add(result.put("importKey", importKey).put("outcome", before == null ? "CREATED" : "UNCHANGED")
                    .put("targetId", saved.get("id").asLong()));
        }
        return answer;
    }

    private void attachment(HttpExchange exchange, String rest, byte[] body) throws IOException {
        Headers headers = exchange.getRequestHeaders();
        String importKey = headers.getFirst("X-Import-Key");
        if (!sha256(body).equals(headers.getFirst("X-Content-Sha256"))) {
            send(exchange, 422, error("첨부 내용이 보낸 값과 다릅니다 — 다시 보내 주세요"));
            return;
        }
        String filename = URLDecoder.decode(headers.getFirst("X-Filename"), StandardCharsets.UTF_8);
        boolean known = attachments.containsKey(importKey);
        ObjectNode saved = fixture("attachment-response").deepCopy();
        saved.put("attachmentId", known ? attachments.get(importKey).get("attachmentId").asLong() : nextId++)
                .put("filename", filename).put("sizeBytes", body.length).put("sha256", sha256(body))
                .put("inlineImage", filename.endsWith(".png")).put("outcome", known ? "UNCHANGED" : "CREATED");
        ObjectNode stored = saved.deepCopy();
        stored.put("authorId", headers.getFirst("X-Author-Id")).put("createdAt", headers.getFirst("X-Created-At"))
                .put("authorName", URLDecoder.decode(headers.getFirst("X-Author-Name"), StandardCharsets.UTF_8));
        attachments.put(importKey, stored);
        contents.put(importKey, body);
        wrote("PUT " + rest);
        send(exchange, 200, saved);
    }

    private ObjectNode lookup(JsonNode request) {
        ObjectNode answer = JSON.createObjectNode();
        ObjectNode items = answer.putObject("items");
        for (JsonNode wanted : request.get("importKeys")) {
            ObjectNode saved = attachments.get(wanted.asText());
            if (saved != null) {
                ObjectNode copy = saved.deepCopy().put("outcome", "UNCHANGED");
                copy.remove(List.of("authorId", "createdAt", "authorName"));
                items.set(wanted.asText(), copy);
            }
        }
        return answer;
    }

    private ObjectNode relations(JsonNode request) {
        ObjectNode answer = JSON.createObjectNode();
        ArrayNode parentResults = answer.putArray("parents");
        for (JsonNode p : request.get("parents")) {
            boolean found = issues.containsKey(p.get("childKey").asText()) && issues.containsKey(p.get("parentKey").asText());
            if (found) {
                parents.put(p.get("childKey").asText(), p.get("parentKey").asText());
            }
            parentResults.addObject().put("childKey", p.get("childKey").asText()).put("outcome", found ? "CREATED" : "MISSING");
        }
        ArrayNode linkResults = answer.putArray("links");
        for (JsonNode l : request.get("links")) {
            boolean found = issues.containsKey(l.get("sourceKey").asText()) && issues.containsKey(l.get("targetKey").asText());
            if (found) {
                links.put(l.get("importKey").asText(), l.deepCopy());
            }
            linkResults.addObject().put("importKey", l.get("importKey").asText()).put("outcome", found ? "CREATED" : "MISSING");
        }
        return answer;
    }

    private ObjectNode stats() {
        ObjectNode stats = fixture("stats-response").deepCopy();
        return stats.put("issues", issues.size()).put("comments", comments.size()).put("attachments", attachments.size())
                .put("attachmentBytes", contents.values().stream().mapToLong(c -> c.length).sum())
                .put("worklogs", worklogs.size()).put("links", links.size()).put("watchers", watchers.size());
    }

    static String sha256(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ObjectNode error(String message) {
        return JSON.createObjectNode().put("error", message);
    }

    private static void send(HttpExchange exchange, int status, JsonNode body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
