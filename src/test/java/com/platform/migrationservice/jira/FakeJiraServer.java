package com.platform.migrationservice.jira;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 실제 HTTP로 뜨는 가짜 Jira. CLOUD는 REST v3·Basic·nextPageToken·accountId, DC는 REST v2·Bearer·startAt·사용자 이름이다.
 * 응답에는 일부러 다른 호스트 주소(self·content)를 넣고, 클라우드 첨부는 redirect=false가 없으면 303을 준다 —
 * 엔진이 그것을 따라가면 테스트가 깨진다.
 */
class FakeJiraServer implements AutoCloseable {

    static final String TOKEN = "jira-secret-token-value";
    static final String EMAIL = "admin@corp.example";
    static final byte[] PNG = new byte[]{(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 1, 2, 3, 4};
    private static final ObjectMapper JSON = new ObjectMapper();

    final JiraKind kind;
    final List<String> requests = Collections.synchronizedList(new ArrayList<>());
    final Map<String, ObjectNode> issues = new LinkedHashMap<>();
    final Map<String, List<ObjectNode>> comments = new LinkedHashMap<>();
    final Map<String, List<ObjectNode>> worklogs = new LinkedHashMap<>();
    final Map<String, byte[]> files = new LinkedHashMap<>();
    /** 다음 n개 요청에 429(Retry-After 1). */
    final AtomicInteger throttle = new AtomicInteger();
    volatile String validToken = TOKEN;
    /** 토큰 주인의 프로필 시간대 — JQL의 절대 시각은 이 시간대로 읽힌다. */
    volatile java.time.ZoneOffset ownerZone = java.time.ZoneOffset.ofHours(9);
    /** 검색 한 번이 끝날 때마다 부른다 — 훑는 사이 원본이 바뀌는 것을 흉내 낸다. */
    volatile Runnable afterSearch;
    private final HttpServer server;

    FakeJiraServer(JiraKind kind) {
        this.kind = kind;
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

    String api() {
        return kind == JiraKind.CLOUD ? "/rest/api/3" : "/rest/api/2";
    }

    @Override
    public void close() {
        server.stop(0);
    }

    // -- 원본 만들기 -----------------------------------------------------

    ObjectNode user(String id, String name, String email) {
        ObjectNode user = JSON.createObjectNode();
        if (kind == JiraKind.CLOUD) {
            user.put("accountId", id);
        } else {
            user.put("key", "JIRAUSER" + id.hashCode()).put("name", id);
        }
        user.put("displayName", name).put("self", "http://elsewhere.example/user/" + id);
        if (email != null) {
            user.put("emailAddress", email);
        }
        return user;
    }

    /** 최소 이슈. 나머지 필드는 테스트가 fields에 넣는다. */
    ObjectNode issue(String id, int number, String title) {
        ObjectNode issue = JSON.createObjectNode().put("id", id).put("key", "DEMO-" + number)
                .put("self", "http://elsewhere.example/issue/" + id);
        ObjectNode fields = issue.putObject("fields");
        fields.put("summary", title);
        fields.put("created", "2026-09-01T09:00:00.000+0900").put("updated", "2026-09-12T10:02:03.000+0900");
        fields.putObject("issuetype").put("id", "1").put("name", "Task").put("subtask", false);
        fields.putObject("status").put("id", "10").put("name", "Open").putObject("statusCategory").put("key", "new");
        fields.putObject("priority").put("id", "3").put("name", "Medium");
        fields.putNull("resolution");
        fields.putNull("description");
        fields.set("reporter", user("mia", "Mia Krystof", "mia@corp.example"));
        fields.putNull("assignee");
        fields.putArray("labels");
        fields.putArray("attachment");
        fields.putArray("issuelinks");
        fields.putArray("components");
        fields.putArray("fixVersions");
        fields.putObject("watches").put("watchCount", 0);
        issue.putObject("renderedFields").putNull("description");
        issue.putObject("names");
        issue.putObject("schema");
        issues.put(id, issue);
        comments.put(id, new ArrayList<>());
        worklogs.put(id, new ArrayList<>());
        return issue;
    }

    static ObjectNode fields(ObjectNode issue) {
        return (ObjectNode) issue.get("fields");
    }

    void description(ObjectNode issue, String html) {
        fields(issue).put("description", "원문");
        ((ObjectNode) issue.get("renderedFields")).put("description", html);
    }

    ObjectNode comment(String issueId, String id, String authorId, String name, String html) {
        ObjectNode comment = JSON.createObjectNode().put("id", id);
        comment.set("author", user(authorId, name, null));
        comment.put("body", "원문").put("renderedBody", html).put("created", "2026-09-02T09:00:00.000+0900")
                .put("updated", "2026-09-02T09:00:00.000+0900");
        comments.get(issueId).add(comment);
        return comment;
    }

    void attachment(ObjectNode issue, String id, String filename, byte[] content, String authorId, String authorName) {
        attachment(issue, id, filename, content, content.length, authorId, authorName);
    }

    void attachment(ObjectNode issue, String id, String filename, byte[] content, long declared, String authorId,
                    String authorName) {
        ObjectNode file = ((ArrayNode) fields(issue).get("attachment")).addObject();
        file.put("id", id).put("filename", filename).put("size", declared).put("mimeType", "application/octet-stream")
                .put("created", "2026-09-03T09:00:00.000+0900").put("content", "http://elsewhere.example/steal/" + id);
        file.set("author", user(authorId, authorName, null));
        files.put(id, content);
    }

    void link(ObjectNode from, ObjectNode to, String id, String typeName) {
        for (boolean outward : new boolean[]{true, false}) {
            ObjectNode link = ((ArrayNode) fields(outward ? from : to).get("issuelinks")).addObject().put("id", id);
            link.putObject("type").put("id", "t-" + typeName).put("name", typeName);
            ObjectNode other = outward ? to : from;
            link.putObject(outward ? "outwardIssue" : "inwardIssue").put("id", other.get("id").asText())
                    .put("key", other.get("key").asText());
        }
    }

    // -- 응답 -----------------------------------------------------------

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath()
                    + (exchange.getRequestURI().getRawQuery() == null ? "" : "?" + exchange.getRequestURI().getRawQuery()));
            String expected = kind == JiraKind.DC ? "Bearer " + validToken
                    : "Basic " + Base64.getEncoder().encodeToString((EMAIL + ":" + validToken).getBytes(StandardCharsets.UTF_8));
            if (!expected.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                send(exchange, 401, JSON.createObjectNode().put("message", "no"));
                return;
            }
            if (throttle.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                exchange.getResponseHeaders().add("Retry-After", "1");
                send(exchange, 429, JSON.createObjectNode());
                return;
            }
            if (path.startsWith("/secure/attachment/") && kind == JiraKind.DC) {
                file(exchange, path.split("/")[3]);
            } else if (!path.startsWith(api())) {
                send(exchange, 404, JSON.createObjectNode());
            } else {
                api(exchange, path.substring(api().length()), query);
            }
        }
    }

    private void api(HttpExchange exchange, String path, Map<String, String> query) throws IOException {
        String[] parts = path.split("/");
        if (path.equals("/myself")) {
            send(exchange, 200, user("admin", "관리자", EMAIL));
        } else if (path.equals("/project/DEMO")) {
            send(exchange, 200, JSON.createObjectNode().put("id", "10000").put("key", "DEMO").put("name", "데모"));
        } else if (path.equals("/project/search") && kind == JiraKind.CLOUD) {
            ObjectNode page = JSON.createObjectNode().put("isLast", true);
            page.putArray("values").addObject().put("id", "10000").put("key", "DEMO").put("name", "데모");
            send(exchange, 200, page);
        } else if (path.equals("/project") && kind == JiraKind.DC) {
            ArrayNode all = JSON.createArrayNode();
            all.addObject().put("id", "10000").put("key", "DEMO").put("name", "데모");
            send(exchange, 200, all);
        } else if (path.equals("/search/approximate-count") && kind == JiraKind.CLOUD) {
            send(exchange, 200, JSON.createObjectNode().put("count", issues.size()));
        } else if (path.equals(kind == JiraKind.CLOUD ? "/search/jql" : "/search")) {
            search(exchange, query);
        } else if (path.startsWith("/attachment/content/") && kind == JiraKind.CLOUD) {
            if (!"false".equals(query.get("redirect"))) {
                exchange.getResponseHeaders().add("Location", "http://elsewhere.example/media");
                send(exchange, 303, JSON.createObjectNode());
            } else {
                file(exchange, parts[3]);
            }
        } else if (path.startsWith("/issue/") && issues.containsKey(parts[2])) {
            issueApi(exchange, parts, query);
        } else {
            send(exchange, 404, JSON.createObjectNode());
        }
    }

    private void issueApi(HttpExchange exchange, String[] parts, Map<String, String> query) throws IOException {
        String id = parts[2];
        if (parts.length == 3) {
            send(exchange, 200, issues.get(id));
            return;
        }
        int start = Integer.parseInt(query.getOrDefault("startAt", "0"));
        switch (parts[3]) {
            case "comment" -> page(exchange, "comments", comments.get(id), start, Integer.parseInt(query.get("maxResults")));
            case "worklog" -> page(exchange, "worklogs", worklogs.get(id), kind == JiraKind.DC ? 0 : start, 5000);
            case "watchers" -> {
                ObjectNode body = JSON.createObjectNode();
                body.set("watchers", issues.get(id).path("testWatchers"));
                send(exchange, 200, body);
            }
            default -> send(exchange, 404, JSON.createObjectNode());
        }
    }

    private void search(HttpExchange exchange, Map<String, String> query) throws IOException {
        List<ObjectNode> all = new ArrayList<>(issues.values());
        java.util.regex.Matcher bound = java.util.regex.Pattern.compile("updated >= \"([^\"]+)\"").matcher(query.get("jql"));
        if (bound.find()) {
            java.time.Instant from = bound.group(1).matches("-\\d+m")
                    ? java.time.Instant.now().plus(java.time.Duration.ofMinutes(Long.parseLong(bound.group(1).replace("m", ""))))
                    : java.time.LocalDateTime.parse(bound.group(1).replace(' ', 'T')).toInstant(ownerZone);
            all.removeIf(i -> JiraIssueImporter.time(i.path("fields"), "updated", null).isBefore(from));
        }
        // 서버가 요청보다 적게 줄 수 있다 — 둘씩 끊는다
        int size = Math.min(2, Integer.parseInt(query.get("maxResults")));
        String token = query.get("nextPageToken");
        int start = kind == JiraKind.CLOUD ? token == null ? 0 : Integer.parseInt(token.substring(5))
                : Integer.parseInt(query.getOrDefault("startAt", "0"));
        ObjectNode page = JSON.createObjectNode();
        ArrayNode found = page.putArray("issues");
        all.subList(Math.min(start, all.size()), Math.min(start + size, all.size())).forEach(i -> {
            ObjectNode copy = i.deepCopy();
            copy.remove(List.of("renderedFields", "names", "schema", "testWatchers"));
            // 검색 응답의 댓글은 앞의 일부만 온다
            List<ObjectNode> notes = comments.get(i.get("id").asText());
            ObjectNode embedded = ((ObjectNode) copy.get("fields")).putObject("comment").put("total", notes.size());
            ArrayNode few = embedded.putArray("comments");
            notes.stream().limit(2).forEach(few::add);
            ((ObjectNode) copy.get("fields")).putObject("worklog").put("total", worklogs.get(i.get("id").asText()).size());
            found.add(copy);
        });
        boolean last = start + size >= all.size();
        if (kind == JiraKind.CLOUD) {
            page.put("isLast", last);
            if (!last) {
                page.put("nextPageToken", "page-" + (start + size));
            }
        } else {
            page.put("total", all.size()).put("startAt", start);
        }
        send(exchange, 200, page);
        Runnable hook = afterSearch;
        if (hook != null) {
            hook.run();
        }
    }

    private void page(HttpExchange exchange, String name, List<ObjectNode> all, int start, int size) throws IOException {
        ObjectNode page = JSON.createObjectNode().put("startAt", start).put("total", all.size());
        ArrayNode items = page.putArray(name);
        all.subList(Math.min(start, all.size()), Math.min(start + size, all.size())).forEach(items::add);
        send(exchange, 200, page);
    }

    private void file(HttpExchange exchange, String id) throws IOException {
        byte[] content = files.get(id);
        if (content == null) {
            send(exchange, 404, JSON.createObjectNode());
            return;
        }
        exchange.sendResponseHeaders(200, content.length);
        exchange.getResponseBody().write(content);
    }

    private static void send(HttpExchange exchange, int status, JsonNode body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> query = new LinkedHashMap<>();
        if (raw != null) {
            for (String pair : raw.split("&")) {
                int eq = pair.indexOf('=');
                query.put(pair.substring(0, eq), URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return query;
    }
}
