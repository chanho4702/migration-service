package com.platform.migrationservice.jira;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.confluence.restriction.FakeMigrationPrincipalResolver;
import com.platform.migrationservice.migration.ratelimit.SourceRateLimiter;
import com.platform.migrationservice.permission.FakePermissionClient;
import com.platform.migrationservice.support.TestLedger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.platform.migrationservice.TestAuth.asUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/** 화면 요청부터 WorkTrack에 쓰는 것까지. 원본과 WorkTrack은 둘 다 실제 HTTP로 뜬 가짜다. */
@SpringBootTest
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class JiraImportFlowTest {

    private static final long ADMIN = 7L;
    private static final long MIA = 42L;
    private static final FakeAlmImportServer alm = new FakeAlmImportServer();
    private static final String ISSUE_2 = ":issue:10002";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("platform.migration.alm.base-uri", alm::url);
        registry.add("platform.migration.alm.internal-token", () -> FakeAlmImportServer.TOKEN);
        registry.add("platform.migration.jira.rate-limit", () -> "1000");
    }

    @Autowired WebApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired FakePermissionClient permissions;
    @Autowired FakeMigrationPrincipalResolver resolver;
    @Autowired FakeJiraMemberDirectory directory;
    @Autowired JiraImportEngine engine;
    @Autowired JiraImportStore store;
    @Autowired SourceRateLimiter limiter;
    MockMvc mvc;
    FakeJiraServer jira;
    final List<String> responses = new ArrayList<>();

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        permissions.reset();
        permissions.allowAll(ADMIN);
        resolver.reset();
        directory.reset();
        directory.add(MIA, "Mia Krystof", true);
        directory.add(99, "로봇", false);
        TestLedger.reset(jdbc);
        jdbc.execute("TRUNCATE jira_import_job CASCADE");
        alm.reset();
        responses.clear();
    }

    @AfterEach
    void close() {
        if (jira != null) {
            jira.close();
        }
        jdbc.execute("TRUNCATE jira_import_job CASCADE");
    }

    // -- 도우미 ----------------------------------------------------------

    private JsonNode call(int status, HttpMethod method, String path, Object body) {
        try {
            var request = request(method, "/api/migration/jira" + path).with(asUser(ADMIN, "관리자"));
            if (body != null) {
                request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
            }
            MvcResult result = mvc.perform(request).andReturn();
            String text = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            responses.add(text);
            assertThat(result.getResponse().getStatus()).as(method + " " + path + " → " + text).isEqualTo(status);
            return text.isEmpty() || text.charAt(0) != '{' && text.charAt(0) != '[' ? null : json.readTree(text);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private JsonNode get(String path) {
        return call(200, HttpMethod.GET, path, null);
    }

    private JsonNode post(String path, Object body) {
        return call(200, HttpMethod.POST, path, body);
    }

    private static ObjectNode object() {
        return FakeAlmImportServer.JSON.createObjectNode();
    }

    private ObjectNode source() {
        ObjectNode source = object().put("kind", jira.kind.name()).put("baseUrl", jira.url()).put("token", FakeJiraServer.TOKEN);
        if (jira.kind == JiraKind.CLOUD) {
            source.put("email", FakeJiraServer.EMAIL);
        }
        return source;
    }

    private long createJob() {
        ObjectNode request = object().put("projectKey", "demo").put("targetProjectId", 7);
        request.set("source", source());
        return call(201, HttpMethod.POST, "/jobs", request).get("id").asLong();
    }

    /** 일이 끝날 때까지 돌린다. 쉬는 시각은 앞당기고, 속도 제한기의 쉼(최대 1초)만 실제로 기다린다. */
    private void drain() {
        long end = System.nanoTime() + 60_000_000_000L;
        while (jdbc.queryForObject("SELECT count(*) FROM jira_import_job WHERE status IN ('ANALYZING', 'RUNNING')",
                Long.class) > 0) {
            assertThat(System.nanoTime()).as("작업이 끝나지 않는다").isLessThan(end);
            if (!engine.tick()) {
                jdbc.update("UPDATE jira_import_job SET ready_at = now()");
                jdbc.update("UPDATE jira_import_issue SET ready_at = now()");
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
    }

    private void decide(long id, String kind, String sourceId, String target) {
        ObjectNode request = object();
        request.putArray("items").addObject().put("kind", kind).put("sourceId", sourceId).put("target", target);
        call(200, HttpMethod.PUT, "/jobs/" + id + "/values", request);
    }

    /** 점검까지 마치고 추천대로 짝지은 작업. */
    private long readyJob() {
        long id = createJob();
        drain();
        assertThat(get("/jobs/" + id).get("status").asText()).isEqualTo("READY");
        for (JsonNode item : get("/jobs/" + id + "/values").get("items")) {
            if (!item.get("kind").asText().equals("USER") && item.get("target").isNull()) {
                decide(id, item.get("kind").asText(), item.get("sourceId").asText(),
                        item.path("suggestion").path("target").asText("DONE"));
            } else if (item.get("kind").asText().equals("USER") && item.get("sourceId").asText().equals("mia")) {
                decide(id, "USER", "mia", String.valueOf(MIA));
            }
        }
        return id;
    }

    private JsonNode runAll(long id, String mode) {
        ObjectNode request = object();
        if (mode != null) {
            request.put("mode", mode);
        }
        post("/jobs/" + id + "/run", request);
        drain();
        return get("/jobs/" + id);
    }

    private Set<String> logCodes(long id) {
        Set<String> codes = new TreeSet<>();
        get("/jobs/" + id + "/log?size=500").get("items").forEach(l -> codes.add(l.get("code").asText()));
        return codes;
    }

    private static ObjectNode named(ObjectNode node, String id, String name) {
        return node.put("id", id).put("name", name);
    }

    private static ObjectNode put(String key, java.util.Map<String, ObjectNode> all) {
        return all.entrySet().stream().filter(e -> e.getKey().endsWith(key)).map(java.util.Map.Entry::getValue)
                .findFirst().orElseThrow();
    }

    /** 상위 이슈·링크·댓글 여러 페이지·제한 댓글·첨부 그림·공격 본문·보안 이슈가 섞인 프로젝트. */
    private void rich(JiraKind kind) {
        jira = new FakeJiraServer(kind);
        ObjectNode epic = jira.issue("10001", 1, "에픽");
        named((ObjectNode) FakeJiraServer.fields(epic).get("issuetype"), "5", "Epic");
        ObjectNode main = jira.issue("10002", 2, "결제 오류");
        ObjectNode f = FakeJiraServer.fields(main);
        if (kind == JiraKind.CLOUD) {
            f.putObject("parent").put("id", "10001").put("key", "DEMO-1");
        } else {
            f.put("customfield_10008", "DEMO-1");
            ((ObjectNode) main.get("schema")).putObject("customfield_10008").put("custom", "com.pyxis.greenhopper.jira:gh-epic-link");
        }
        f.putArray("customfield_10020").addObject().put("name", "스프린트 1");
        ((ObjectNode) main.get("schema")).putObject("customfield_10020").put("custom", "com.pyxis.greenhopper.jira:gh-sprint");
        f.put("customfield_10030", "고객사");
        ((ObjectNode) main.get("names")).put("customfield_10030", "고객");
        f.set("assignee", jira.user("jun", "Jun Park", null));
        ((ArrayNode) f.get("labels")).add("auto").add("결제");
        f.put("duedate", "2026-10-01").put("timeoriginalestimate", 5400);
        ((ArrayNode) f.get("components")).addObject().put("id", "1").put("name", "백엔드");
        ((ArrayNode) f.get("fixVersions")).addObject().put("id", "1").put("name", "1.0").put("released", true)
                .put("archived", false).put("releaseDate", "2026-10-31");
        f.putObject("watches").put("watchCount", 2);
        ArrayNode watchers = main.putArray("testWatchers");
        watchers.add(jira.user("mia", "Mia Krystof", null));
        watchers.add(jira.user("jun", "Jun Park", null));
        jira.attachment(main, "601", "shot.png", FakeJiraServer.PNG, "mia", "Mia Krystof");
        jira.attachment(main, "602", "보고서 1 #2.txt", "보고서 본문".getBytes(StandardCharsets.UTF_8), "jun", "Jun Park");
        jira.description(main, "<p>화면 <img src=\"/secure/attachment/601/shot.png\"></p><script>alert(1)</script>"
                + "<p onclick=\"x()\"><a href=\"javascript:alert(1)\">링크</a> <a href=\"" + jira.url() + "/browse/DEMO-1\">DEMO-1</a></p>");
        for (int i = 1; i <= 120; i++) {
            jira.comment("10002", String.valueOf(7000 + i), i % 2 == 0 ? "mia" : "jun", i % 2 == 0 ? "Mia Krystof" : "Jun Park",
                    "<p>댓글 " + i + "</p>" + (i == 3 ? "<p><img src=\"" + jira.url() + "/secure/attachment/601/shot.png\"></p>" : ""));
        }
        jira.comment("10002", "7900", "jun", "Jun Park", "<p>비밀 연봉</p>").putObject("visibility").put("type", "role")
                .put("value", "Administrators");
        ObjectNode internal = jira.comment("10002", "7901", "jun", "Jun Park", "<p>비밀 메모</p>");
        if (kind == JiraKind.CLOUD) {
            internal.put("jsdPublic", false);
        } else {
            internal.putArray("properties").addObject().put("key", "sd.public.comment").putObject("value").put("internal", true);
        }
        ObjectNode worklog = object().put("id", "801").put("timeSpentSeconds", 3600).put("comment", "작업함")
                .put("started", "2026-09-04T00:30:00.000+0900").put("created", "2026-09-04T09:00:00.000+0900");
        worklog.set("author", jira.user("mia", "Mia Krystof", null));
        jira.worklogs.get("10002").add(worklog);
        ObjectNode hidden = worklog.deepCopy().put("id", "802");
        hidden.putObject("visibility").put("type", "group").put("value", "jira-admins");
        jira.worklogs.get("10002").add(hidden);
        ObjectNode done = jira.issue("10003", 4, "끝난 일");
        ObjectNode status = named((ObjectNode) FakeJiraServer.fields(done).get("status"), "30", "Closed");
        status.putObject("statusCategory").put("key", "done");
        FakeJiraServer.fields(done).put("resolutiondate", "2026-09-10T09:00:00.000+0900");
        jira.link(main, done, "901", "Blocks");
        ObjectNode secured = jira.issue("10004", 5, "보안 이슈");
        FakeJiraServer.fields(secured).putObject("security").put("id", "1").put("name", "임원");
    }

    // -- 처음부터 끝까지 -----------------------------------------------------

    @ParameterizedTest
    @EnumSource(JiraKind.class)
    void 점검하고_짝짓고_댓글과_첨부까지_옮긴다(JiraKind kind, CapturedOutput output) throws Exception {
        rich(kind);
        if (kind == JiraKind.DC) {
            resolver.mapUser("mia", MIA);
        } else {
            resolver.mapUser("mia.krystof", MIA);
        }
        ObjectNode probe = object();
        probe.set("source", source());
        assertThat(post("/probe", probe).get("projects").get(0).get("key").asText()).isEqualTo("DEMO");
        assertThat(post("/probe", probe.put("projectKey", "DEMO")).get("issueCount").asLong()).isEqualTo(4);

        long id = createJob();
        drain();
        JsonNode job = get("/jobs/" + id);
        assertThat(job.get("status").asText()).isEqualTo("READY");
        assertThat(job.get("keepsKeys").asBoolean()).isTrue();
        assertThat(job.get("progress").get("comments").asLong()).isEqualTo(122);

        // 이메일이 보이면 자동, 안 보이면 이름으로 후보만. 이름이 같은 값은 자동으로 짝짓는다
        JsonNode values = get("/jobs/" + id + "/values");
        JsonNode mia = find(values, "USER", "mia");
        assertThat(mia.get("decidedBy").asText()).isEqualTo(kind == JiraKind.DC ? "AUTO" : "null");
        assertThat(mia.get("suggestion").path("name").asText()).isEqualTo(kind == JiraKind.DC ? "" : "Mia Krystof");
        assertThat(find(values, "TYPE", "1").get("target").asText()).isEqualTo("task");
        assertThat(find(values, "STATUS", "10").get("target").isNull()).isTrue();
        assertThat(find(values, "STATUS", "10").get("suggestion").get("target").asText()).isEqualTo("todo");

        JsonNode before = get("/jobs/" + id + "/preflight");
        assertThat(before.get("blocked").asBoolean()).isTrue();
        assertThat(codes(before)).contains("VALUES_UNMAPPED", "USERS_UNMAPPED", "SOURCE_NUMBER_GAPS", "KEYS_KEPT");
        assertThat(call(409, HttpMethod.POST, "/jobs/" + id + "/run", object()).get("error").asText()).contains("짝짓지 않은 값");
        assertThat(alm.issues).isEmpty();

        decide(id, "STATUS", "10", "todo");
        decide(id, "STATUS", "30", "done");
        decide(id, "USER", "mia", String.valueOf(MIA));
        assertThat(get("/jobs/" + id + "/preflight").get("blocked").asBoolean()).isFalse();

        job = runAll(id, null);
        assertThat(job.get("status").asText()).isEqualTo("COMPLETED_WITH_WARNINGS");
        assertThat(job.get("hasToken").asBoolean()).isFalse();

        // 이슈: 번호·시각·상태·라벨이 남고 보안 이슈는 오지 않는다
        assertThat(alm.issues.values().stream().map(i -> i.get("number").asInt())).containsExactlyInAnyOrder(1, 2, 4);
        ObjectNode main = alm.issue(2);
        assertThat(main.get("createdAt").asText()).startsWith("2026-09-01T00:00:00");
        assertThat(main.get("reporterId").asLong()).isEqualTo(MIA);
        assertThat(main.get("assigneeId").isNull()).isTrue();
        assertThat(main.get("estimateHours").asDouble()).isEqualTo(1.5);
        assertThat(main.get("dueDate").asText()).isEqualTo("2026-10-01");
        assertThat(main.get("labels").toString()).isEqualTo("[\"auto-jira\",\"결제\"]");
        assertThat(main.get("components").toString()).isEqualTo("[\"백엔드\"]");
        assertThat(alm.issue(4).get("status").asText()).isEqualTo("done");
        assertThat(alm.issue(4).get("resolution").asText()).isEqualTo("DONE");

        // 첨부: 내용이 같고 본문·댓글의 그림이 우리 주소를 본다
        assertThat(put(":attachment:601", alm.attachments).get("authorId").asText()).isEqualTo(String.valueOf(MIA));
        ObjectNode report = put(":attachment:602", alm.attachments);
        assertThat(report.get("filename").asText()).isEqualTo("보고서 1 #2.txt");
        assertThat(report.get("authorId").asText()).isEqualTo("0");
        assertThat(report.get("authorName").asText()).isEqualTo("Jun Park");
        String inline = "/api/alm/attachments/" + put(":attachment:601", alm.attachments).get("attachmentId").asLong() + "/inline";
        assertThat(main.get("description").asText()).contains("<img src=\"" + inline + "\"", "/alm/browse/DEMO-1")
                .doesNotContain("script", "javascript", "onclick", "/secure/attachment");

        // 댓글: 여러 페이지를 끝까지, 순서대로, 제한된 것은 빼고
        assertThat(alm.comments).hasSize(120);
        assertThat(alm.comments.values().stream().map(c -> c.get("body").asText()).limit(2))
                .containsExactly("<p>댓글 1</p>", "<p>댓글 2</p>");
        assertThat(put(":comment:7003", alm.comments).get("body").asText()).contains(inline);
        assertThat(put(":comment:7001", alm.comments).get("authorId").asLong()).isZero();
        assertThat(put(":comment:7001", alm.comments).get("authorName").asText()).isEqualTo("Jun Park");
        assertThat(alm.comments.values().toString()).doesNotContain("비밀");
        assertThat(alm.worklogs).hasSize(1);
        assertThat(put(":worklog:801", alm.worklogs).toString()).contains("\"2026-09-04\"");
        assertThat(alm.watchers.values()).containsExactly(List.of(MIA));

        // 관계: 링크는 양쪽 이슈에 있지만 하나만
        assertThat(alm.parents).hasSize(1);
        assertThat(alm.links).hasSize(1);
        JsonNode link = alm.links.values().iterator().next();
        assertThat(link.get("sourceKey").asText()).endsWith(ISSUE_2);
        assertThat(link.get("targetKey").asText()).endsWith(":issue:10003");

        assertThat(logCodes(id)).contains("COMMENT_RESTRICTED", "WORKLOG_RESTRICTED", "ISSUE_RESTRICTED", "LABEL_RENAMED",
                "ASSIGNEE_UNMAPPED", "SPRINT_NOT_IMPORTED", "CUSTOM_FIELD_NOT_IMPORTED", "USER_UNMAPPED", "WATCHERS_UNMAPPED");
        JsonNode lines = get("/jobs/" + id + "/report").get("lines");
        assertThat(lines.get(1).toString()).contains("\"source\":122", "\"imported\":120", "\"skipped\":2", "\"failed\":0");
        assertThat(lines.get(2).toString()).contains("\"source\":2", "\"imported\":2");
        call(200, HttpMethod.GET, "/jobs/" + id + "/report.csv", null);
        assertThat(responses.get(responses.size() - 1)).startsWith("\uFEFF").contains("\"DEMO-2\"", "COMMENT_RESTRICTED");
        assertThat(alm.completions).hasSize(1);

        // 토큰은 응답에도 로그에도 DB에도 남지 않는다
        String basic = Base64.getEncoder().encodeToString((FakeJiraServer.EMAIL + ":" + FakeJiraServer.TOKEN).getBytes(StandardCharsets.UTF_8));
        assertThat(String.join("\n", responses)).doesNotContain(FakeJiraServer.TOKEN, basic, FakeAlmImportServer.TOKEN);
        assertThat(output.getAll()).doesNotContain(FakeJiraServer.TOKEN, basic, FakeAlmImportServer.TOKEN);
        assertThat(jdbc.queryForObject("SELECT auth_token FROM jira_import_job WHERE id = ?", String.class, id)).isNull();
        // 응답이 알려 준 주소로는 한 번도 가지 않았다
        assertThat(jira.requests).noneMatch(r -> r.contains("elsewhere") || r.contains("steal"));
        assertThat(leftovers()).isEmpty();
    }

    private static JsonNode find(JsonNode values, String kind, String sourceId) {
        for (JsonNode item : values.get("items")) {
            if (item.get("kind").asText().equals(kind) && item.get("sourceId").asText().equals(sourceId)) {
                return item;
            }
        }
        throw new AssertionError(kind + " " + sourceId + " 없음: " + values);
    }

    private static Set<String> codes(JsonNode preflight) {
        Set<String> codes = new TreeSet<>();
        preflight.get("checks").forEach(c -> codes.add(c.get("code").asText()));
        return codes;
    }

    private static List<Path> leftovers() throws Exception {
        Path root = Path.of(System.getProperty("java.io.tmpdir"), "migration-service-staging-test", "jira");
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(Files::isRegularFile).toList();
        }
    }

    // -- 끊김·재실행 --------------------------------------------------------

    /** 원본 id → 내용. 두 번 만들어졌다면 id가 달라지거나 수가 는다. */
    private String snapshot() {
        TreeMap<String, Object> all = new TreeMap<>();
        all.putAll(alm.issues);
        all.putAll(alm.comments);
        all.putAll(alm.worklogs);
        all.putAll(alm.attachments);
        all.putAll(alm.links);
        all.put("parents", alm.parents);
        return all.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue().toString().replaceAll("\"(id|attachmentId)\":\\d+", "")
                .replaceAll("attachments/\\d+/inline", "attachments/N/inline").replaceAll("\"outcome\":\"\\w+\"", ""))
                .collect(Collectors.joining("\n"));
    }

    @Test
    void 어느_쓰기에서_응답이_끊겨도_결과가_같고_두_번_생기지_않는다() {
        rich(JiraKind.CLOUD);
        long first = readyJob();
        runAll(first, null);
        String clean = snapshot().replace(":" + jira.url(), "");
        int writes = alm.writes.size();
        assertThat(writes).isGreaterThan(8);
        for (int cut = 1; cut <= writes; cut++) {
            alm.reset();
            jdbc.execute("TRUNCATE jira_import_job CASCADE");
            long id = readyJob();
            AtomicInteger seen = new AtomicInteger();
            int at = cut;
            alm.afterWrite = what -> {
                if (seen.incrementAndGet() == at) {
                    throw new IllegalStateException("응답 전에 끊김");
                }
            };
            JsonNode job = runAll(id, null);
            assertThat(job.get("status").asText()).as("끊은 자리 " + cut).isEqualTo("COMPLETED_WITH_WARNINGS");
            assertThat(snapshot().replace(":" + jira.url(), "")).as("끊은 자리 " + cut).isEqualTo(clean);
        }
    }

    @Test
    void 이슈_처리_중에_멈추고_이어서_해도_두_번_생기지_않는다() {
        rich(JiraKind.DC);
        long id = readyJob();
        alm.afterWrite = what -> {
            if (what.endsWith("/comments")) {
                alm.afterWrite = null;
                store.stop(id, "PAUSED", List.of("RUNNING"), null, false);
            }
        };
        post("/jobs/" + id + "/run", object());
        drain();
        assertThat(get("/jobs/" + id).get("status").asText()).isEqualTo("PAUSED");
        assertThat(alm.comments.size()).isBetween(1, 119);
        int files = alm.attachments.size();

        post("/jobs/" + id + "/resume", null);
        jira.requests.clear();
        drain();
        assertThat(get("/jobs/" + id).get("status").asText()).isEqualTo("COMPLETED_WITH_WARNINGS");
        assertThat(alm.comments).hasSize(120);
        assertThat(alm.attachments).hasSize(files);
        // 이미 올린 첨부는 원본에서 다시 받지 않는다
        assertThat(jira.requests).noneMatch(r -> r.contains("/secure/attachment/"));
    }

    @Test
    void 워커가_죽으면_점유가_끝난_뒤_다른_워커가_이어받는다() {
        rich(JiraKind.CLOUD);
        long id = readyJob();
        post("/jobs/" + id + "/run", object());
        // 집어만 놓고 죽은 워커
        JiraImportStore.IssueRow dead = store.claimIssue(java.time.Duration.ofMinutes(5)).orElseThrow();
        engine.tick();
        assertThat(store.holds(dead)).isTrue();
        jdbc.update("UPDATE jira_import_issue SET lease_until = now() - interval '1 second' WHERE id = ?", dead.id());
        drain();
        assertThat(alm.issues).hasSize(3);
        // 늦게 돌아온 워커의 결과는 버린다
        assertThat(store.finishIssue(dead, "FAILED", "X", null, null, dead.counts())).isFalse();
    }

    @Test
    void 같은_작업을_전부_다시_돌려도_두_번_생기지_않는다() {
        rich(JiraKind.CLOUD);
        long id = readyJob();
        runAll(id, null);
        String first = snapshot();
        // 끝난 작업은 토큰을 지웠다
        assertThat(call(409, HttpMethod.POST, "/jobs/" + id + "/run", object()).get("error").asText()).contains("토큰을 다시 입력");
        call(200, HttpMethod.PUT, "/jobs/" + id + "/credentials", object().put("token", FakeJiraServer.TOKEN));
        JsonNode job = runAll(id, "FULL");
        assertThat(job.get("status").asText()).isEqualTo("COMPLETED_WITH_WARNINGS");
        assertThat(snapshot()).isEqualTo(first);
        assertThat(alm.issues).hasSize(3);
        assertThat(alm.completions).hasSize(2);
    }

    @Test
    void 변경분은_바뀐_이슈만_읽는다() {
        rich(JiraKind.DC);
        long id = readyJob();
        runAll(id, null);
        ObjectNode main = jira.issues.get("10002");
        FakeJiraServer.fields(main).put("summary", "고친 제목").put("updated", java.time.Instant.now().truncatedTo(
                java.time.temporal.ChronoUnit.SECONDS).toString());
        jira.comment("10002", "7902", "mia", "Mia Krystof", "<p>새 댓글</p>");
        call(200, HttpMethod.PUT, "/jobs/" + id + "/credentials", object().put("token", FakeJiraServer.TOKEN));
        jira.requests.clear();
        runAll(id, null);
        assertThat(alm.issue(2).get("title").asText()).isEqualTo("고친 제목");
        assertThat(alm.comments).hasSize(121);
        assertThat(jira.requests).anyMatch(r -> r.contains("updated") && r.contains("-") && r.contains("search"));
        assertThat(jira.requests).noneMatch(r -> r.contains("/issue/10001") || r.contains("/issue/10003"));
    }

    // -- 거부와 실패 ---------------------------------------------------------

    @Test
    void 같은_번호가_있으면_막고_원하면_그것만_건너뛴다() {
        rich(JiraKind.CLOUD);
        alm.occupied.add(2L);
        long id = readyJob();
        JsonNode preflight = get("/jobs/" + id + "/preflight");
        assertThat(preflight.get("conflictCount").asLong()).isEqualTo(1);
        assertThat(preflight.get("conflicts").get(0).get("targetKey").asText()).isEqualTo("DEMO-2");
        assertThat(call(409, HttpMethod.POST, "/jobs/" + id + "/run", object()).get("error").asText()).contains("같은 번호");
        post("/jobs/" + id + "/run", object().put("skipConflicts", true));
        drain();
        assertThat(alm.issues.values().stream().map(i -> i.get("number").asInt())).containsExactlyInAnyOrder(1, 4);
        assertThat(logCodes(id)).contains("KEY_CONFLICT", "RELATION_MISSING");
    }

    @Test
    void 속도_제한을_받으면_쉬었다가_이어서_하고_시도_횟수를_쓰지_않는다() {
        rich(JiraKind.CLOUD);
        long id = readyJob();
        jira.throttle.set(3);
        post("/jobs/" + id + "/run", object());
        engine.tick();
        JsonNode waiting = get("/jobs/" + id);
        assertThat(waiting.get("status").asText()).isEqualTo("RUNNING");
        assertThat(waiting.get("errorCode").asText()).isEqualTo("JIRA_THROTTLED");
        assertThat(waiting.get("retryAt").isNull()).isFalse();
        drain();
        assertThat(alm.comments).hasSize(120);
        assertThat(jdbc.queryForObject("SELECT max(attempts) FROM jira_import_issue", Integer.class)).isZero();
        assertThat(get("/jobs/" + id).get("errorCode").isNull()).isTrue();
    }

    @Test
    void 상한을_넘거나_크기가_다른_첨부는_사유와_원본_주소를_남기고_나머지는_옮긴다() throws Exception {
        rich(JiraKind.DC);
        ObjectNode main = jira.issues.get("10002");
        jira.attachment(main, "603", "big.iso", new byte[10], 2L << 30, "mia", "Mia Krystof");
        jira.attachment(main, "604", "broken.bin", new byte[10], 20, "mia", "Mia Krystof");
        jira.attachment(main, "605", "empty.txt", new byte[0], "mia", "Mia Krystof");
        long id = readyJob();
        assertThat(codes(get("/jobs/" + id + "/preflight"))).contains("ATTACHMENT_OVER_LIMIT");
        runAll(id, null);
        assertThat(alm.attachments).hasSize(2);
        assertThat(alm.comments).hasSize(120);
        JsonNode issue = get("/jobs/" + id + "/issues?status=PARTIAL").get("items").get(0);
        assertThat(issue.get("attachmentsFailed").asInt()).isEqualTo(3);
        List<String> messages = new ArrayList<>();
        get("/jobs/" + id + "/log?severity=ERROR").get("items")
                .forEach(l -> messages.add(l.get("message").asText() + " " + l.get("sourceUrl").asText()));
        assertThat(messages).hasSize(3).anyMatch(m -> m.contains("이관 상한") && m.endsWith("/secure/attachment/603/big.iso"))
                .anyMatch(m -> m.contains("크기가 원본이 알려 준 크기와 다릅니다")).anyMatch(m -> m.contains("빈 파일"));
        assertThat(leftovers()).isEmpty();
    }

    @Test
    void 실행_중_토큰이_막히면_이슈를_태우지_않고_멈추고_새_토큰으로_이어서_한다() {
        rich(JiraKind.CLOUD);
        long id = readyJob();
        jira.validToken = "new-token";
        JsonNode job = runAll(id, null);
        assertThat(job.get("status").asText()).isEqualTo("PAUSED");
        assertThat(job.get("errorCode").asText()).isEqualTo("JIRA_AUTH");
        assertThat(job.get("progress").get("failed").asLong()).isZero();
        assertThat(call(400, HttpMethod.PUT, "/jobs/" + id + "/credentials", object().put("token", FakeJiraServer.TOKEN))
                .get("error").asText()).contains("로그인 정보를 거부");
        call(200, HttpMethod.PUT, "/jobs/" + id + "/credentials", object().put("token", "new-token"));
        post("/jobs/" + id + "/resume", null);
        drain();
        assertThat(alm.issues).hasSize(3);
    }

    @Test
    void WorkTrack이_내려가면_기다렸다가_이어서_한다() {
        rich(JiraKind.CLOUD);
        long id = readyJob();
        post("/jobs/" + id + "/run", object());
        alm.down = true;
        engine.tick();
        assertThat(get("/jobs/" + id).get("errorCode").asText()).isEqualTo("ALM_UNAVAILABLE");
        assertThat(call(503, HttpMethod.GET, "/jobs/" + id + "/preflight", null).get("error").asText()).contains("WorkTrack");
        alm.down = false;
        drain();
        assertThat(alm.issues).hasSize(3);
        assertThat(get("/jobs/" + id).get("progress").get("failed").asLong()).isZero();
    }

    @Test
    void 점검_뒤에_생긴_모르는_값은_그_이슈만_실패로_남기고_짝지으면_다시_된다() {
        rich(JiraKind.CLOUD);
        long id = readyJob();
        named((ObjectNode) FakeJiraServer.fields(jira.issues.get("10003")).get("status"), "77", "검수 중");
        runAll(id, null);
        assertThat(get("/jobs/" + id + "/issues?status=FAILED").get("items").get(0).get("errorCode").asText()).isEqualTo("VALUE_UNMAPPED");
        assertThat(alm.issues).hasSize(2);
        decide(id, "STATUS", "77", "doing");
        call(200, HttpMethod.PUT, "/jobs/" + id + "/credentials", object().put("token", FakeJiraServer.TOKEN));
        runAll(id, "RETRY");
        assertThat(alm.issue(4).get("status").asText()).isEqualTo("doing");
        assertThat(alm.links).hasSize(1);
    }

    @Test
    void 잘못된_짝짓기와_권한_없는_사용자를_거부한다() throws Exception {
        rich(JiraKind.CLOUD);
        long id = createJob();
        drain();
        for (String[] bad : new String[][]{{"STATUS", "10", "nope"}, {"STATUS", "10", "-"}, {"USER", "jun", "99"},
                {"USER", "jun", "12345"}, {"USER", "nobody", "42"}, {"WHAT", "1", "1"}}) {
            ObjectNode request = object();
            request.putArray("items").addObject().put("kind", bad[0]).put("sourceId", bad[1]).put("target", bad[2]);
            call(400, HttpMethod.PUT, "/jobs/" + id + "/values", request);
        }
        directory.down = true;
        ObjectNode person = object();
        person.putArray("items").addObject().put("kind", "USER").put("sourceId", "jun").put("target", "42");
        call(503, HttpMethod.PUT, "/jobs/" + id + "/values", person);
        directory.down = false;
        ObjectNode injected = object().put("projectKey", "DEMO\" OR project = \"HR");
        injected.set("source", source());
        call(400, HttpMethod.POST, "/jobs", injected);
        permissions.reset();
        call(403, HttpMethod.GET, "/jobs", null);
        call(403, HttpMethod.POST, "/jobs/" + id + "/run", object());
        call(403, HttpMethod.GET, "/jobs/" + id + "/report.csv", null);
        call(403, HttpMethod.POST, "/probe", object().set("source", source()));
    }

    @Test
    void 사람이_AI_직원이면_자동으로도_후보로도_짝짓지_않는다() {
        rich(JiraKind.DC);
        resolver.mapUser("mia", 99);
        long id = createJob();
        drain();
        JsonNode mia = find(get("/jobs/" + id + "/values"), "USER", "mia");
        assertThat(mia.get("target").isNull()).isTrue();
        assertThat(mia.get("suggestion").isNull()).isTrue();
    }

    @Test
    void 대상_프로젝트_키가_다르면_번호만_지키고_본문_링크도_새_키를_본다() {
        rich(JiraKind.CLOUD);
        alm.key = "PAY";
        long id = readyJob();
        assertThat(codes(get("/jobs/" + id + "/preflight"))).contains("KEYS_CHANGE");
        assertThat(get("/jobs/" + id).get("keepsKeys").asBoolean()).isFalse();
        runAll(id, null);
        assertThat(get("/jobs/" + id + "/issues").get("items").get(1).get("targetKey").asText()).isEqualTo("PAY-2");
        assertThat(alm.issue(2).get("description").asText()).contains("/alm/browse/PAY-1");
    }

    @Test
    void 엑셀_수식으로_읽힐_제목은_글자로_막는다() {
        jira = new FakeJiraServer(JiraKind.CLOUD);
        jira.issue("1", 1, "=HYPERLINK(\"http://evil.example\",\"눌러\")");
        long id = readyJob();
        runAll(id, null);
        call(200, HttpMethod.GET, "/jobs/" + id + "/report.csv", null);
        assertThat(responses.get(responses.size() - 1)).contains("\"'=HYPERLINK(\"\"http://evil.example\"\"");
    }

    @Test
    void 원본이_다른_주소로_보내면_따라가지_않고_자격증명도_보내지_않는다() throws Exception {
        List<String> stolen = new ArrayList<>();
        var other = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        other.createContext("/", e -> {
            stolen.add(String.valueOf(e.getRequestHeaders().getFirst("Authorization")));
            e.sendResponseHeaders(200, -1);
            e.close();
        });
        var moved = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        moved.createContext("/", e -> {
            e.getResponseHeaders().add("Location", "http://127.0.0.1:" + other.getAddress().getPort() + "/login");
            e.sendResponseHeaders(302, -1);
            e.close();
        });
        other.start();
        moved.start();
        try {
            ObjectNode probe = object();
            probe.putObject("source").put("kind", "DC").put("token", FakeJiraServer.TOKEN)
                    .put("baseUrl", "http://127.0.0.1:" + moved.getAddress().getPort());
            assertThat(call(400, HttpMethod.POST, "/probe", probe).get("error").asText()).contains("다른 주소로 보냈습니다");
            assertThat(stolen).isEmpty();
        } finally {
            other.stop(0);
            moved.stop(0);
        }
    }

    @Test
    void 대상_프로젝트가_사라지면_점검이_막고_실행하지_않는다() {
        rich(JiraKind.CLOUD);
        long id = readyJob();
        jdbc.update("UPDATE jira_import_job SET target_project_id = 8 WHERE id = ?", id);
        assertThat(codes(get("/jobs/" + id + "/preflight"))).contains("TARGET_GONE");
        call(409, HttpMethod.POST, "/jobs/" + id + "/run", object());
        call(409, HttpMethod.GET, "/jobs/" + id + "/values", null);
        call(409, HttpMethod.PUT, "/jobs/" + id + "/target", object().put("projectId", 8));
        assertThat(alm.issues).isEmpty();
    }

    @Test
    void 비밀_키를_돌리면_저장된_토큰을_새_키로_다시_암호화한다() {
        rich(JiraKind.CLOUD);
        long id = createJob();
        var rotated = new com.platform.migrationservice.migration.secret.MigrationSecretCipher(
                "new-key-material-0123456789,test-migration-secret-key-0123456789abcdef");
        new JiraTokenReencryption(store, rotated).run(null);
        String stored = jdbc.queryForObject("SELECT auth_token FROM jira_import_job WHERE id = ?", String.class, id);
        assertThat(rotated.isCurrent(stored)).isTrue();
        assertThat(rotated.decrypt(stored)).isEqualTo(FakeJiraServer.TOKEN);
    }

    @Test
    void 원본_토큰은_암호문으로만_저장하고_취소하면_지운다() {
        rich(JiraKind.CLOUD);
        long id = createJob();
        assertThat(jdbc.queryForObject("SELECT auth_token FROM jira_import_job WHERE id = ?", String.class, id))
                .isNotBlank().doesNotContain(FakeJiraServer.TOKEN);
        call(409, HttpMethod.DELETE, "/jobs/" + id, null);
        post("/jobs/" + id + "/cancel", null);
        assertThat(jdbc.queryForObject("SELECT auth_token FROM jira_import_job WHERE id = ?", String.class, id)).isNull();
        call(204, HttpMethod.DELETE, "/jobs/" + id, null);
        call(404, HttpMethod.GET, "/jobs/" + id, null);
    }

    // -- 독립 리뷰에서 나온 것 ------------------------------------------------

    @Test
    void 전역_권한이_있어도_관리자가_아니면_쓸_수_없다() throws Exception {
        rich(JiraKind.CLOUD);
        long id = createJob();
        permissions.reset();
        permissions.grantGlobalWithoutAdmin(ADMIN);
        call(403, HttpMethod.GET, "/jobs", null);
        call(403, HttpMethod.GET, "/jobs/" + id, null);
        call(403, HttpMethod.POST, "/probe", object().set("source", source()));
    }

    @Test
    void 다시_점검하다_실패하면_옛_목록으로_실행하지_않는다() {
        rich(JiraKind.CLOUD);
        long id = readyJob();
        jira.validToken = "expired";
        post("/jobs/" + id + "/analyze", null);
        drain();
        JsonNode job = get("/jobs/" + id);
        assertThat(job.get("status").asText()).isEqualTo("FAILED");
        assertThat(codes(get("/jobs/" + id + "/preflight"))).contains("NOT_ANALYZED");
        call(409, HttpMethod.POST, "/jobs/" + id + "/run", object());
    }

    @Test
    void 대상을_고르는_사이_실행이_시작되면_바꾸지_않는다() {
        rich(JiraKind.CLOUD);
        long id = readyJob();
        alm.onProject = () -> jdbc.update("UPDATE jira_import_job SET status = 'RUNNING', phase = 'ISSUES', run_no = 1, run_by = 7, "
                + "ready_at = now() + interval '1 hour' WHERE id = ?", id);
        assertThat(call(409, HttpMethod.PUT, "/jobs/" + id + "/target", object().put("projectId", 7)).get("error").asText())
                .contains("바뀌었습니다");
    }

    @Test
    void 점검한_대상이_바뀌었으면_실행하지_않는다() {
        rich(JiraKind.CLOUD);
        long id = readyJob();
        alm.onProject = () -> jdbc.update("UPDATE jira_import_job SET target_project_id = 8 WHERE id = ?", id);
        call(409, HttpMethod.POST, "/jobs/" + id + "/run", object());
        assertThat(jdbc.queryForObject("SELECT run_no FROM jira_import_job WHERE id = ?", Integer.class, id)).isZero();
    }

    @Test
    void 설치형도_평문_주소로는_토큰을_보내지_않는다() {
        ObjectNode probe = object();
        probe.putObject("source").put("kind", "DC").put("token", FakeJiraServer.TOKEN).put("baseUrl", "http://jira.corp.invalid");
        assertThat(call(400, HttpMethod.POST, "/probe", probe).get("error").asText()).contains("https");
    }

    @Test
    void 허용_속도가_아주_낮아도_이슈를_끝까지_옮긴다() {
        jira = new FakeJiraServer(JiraKind.CLOUD);
        jira.issue("1", 1, "느린 원본");
        jira.comment("1", "11", "mia", "Mia Krystof", "<p>댓글</p>");
        long id = readyJob();
        // 요청 하나에 2.2초 — 한 번에 기다려 주는 2초보다 길다
        limiter.setBudget("jira:" + jira.url(), 0.45);
        JsonNode job = runAll(id, null);
        assertThat(job.get("progress").get("done").asLong()).isEqualTo(1);
        assertThat(alm.comments).hasSize(1);
    }

    @Test
    void 이미_올린_첨부는_남은_공간_계산에_넣지_않는다() {
        rich(JiraKind.CLOUD);
        long id = readyJob();
        alm.storageFreeBytes = 5L;
        assertThat(codes(get("/jobs/" + id + "/preflight"))).contains("STORAGE_LOW");
        alm.storageFreeBytes = 1_000_000L;
        runAll(id, null);
        alm.storageFreeBytes = 5L;
        assertThat(codes(get("/jobs/" + id + "/preflight"))).doesNotContain("STORAGE_LOW");
    }

    @Test
    void 타입이_쓸_수_없는_상태로_짝지으면_실행_전에_막는다() {
        rich(JiraKind.CLOUD);
        alm.epicStatuses = List.of("done");
        long id = readyJob();
        JsonNode preflight = get("/jobs/" + id + "/preflight");
        assertThat(codes(preflight)).contains("STATUS_NOT_ALLOWED");
        assertThat(preflight.get("checks").toString()).contains("에픽", "할 일", "Epic", "Open");
        assertThat(call(409, HttpMethod.POST, "/jobs/" + id + "/run", object()).get("error").asText()).contains("에픽");
        alm.epicStatuses = List.of("todo", "done");
        assertThat(codes(get("/jobs/" + id + "/preflight"))).doesNotContain("STATUS_NOT_ALLOWED");
    }

    @ParameterizedTest
    @ValueSource(ints = {-12, -5, 0, 9, 14})
    void 변경분의_시작은_훑는_동안_그대로고_토큰_주인의_시간대와_상관없다(int zone) {
        rich(JiraKind.DC);
        jira.ownerZone = java.time.ZoneOffset.ofHours(zone);
        long id = readyJob();
        runAll(id, null);
        java.time.Instant synced = jdbc.queryForObject("SELECT synced_at FROM jira_import_job WHERE id = ?",
                java.sql.Timestamp.class, id).toInstant();
        // 훑기를 시작한 바로 그때 바뀐 이슈 셋 — 두 쪽에 걸친다
        String just = java.time.OffsetDateTime.ofInstant(synced.minusSeconds(60), java.time.ZoneOffset.ofHours(9))
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSxx"));
        for (String issue : List.of("10001", "10002", "10003")) {
            FakeJiraServer.fields(jira.issues.get(issue)).put("updated", just).put("summary", "고친 " + issue);
        }
        call(200, HttpMethod.PUT, "/jobs/" + id + "/credentials", object().put("token", FakeJiraServer.TOKEN));
        jira.requests.clear();
        runAll(id, "DELTA");
        List<String> queries = jira.requests.stream().filter(r -> r.contains("/search?"))
                .map(r -> r.replaceAll(".*jql=([^&]*).*", "$1")).toList();
        assertThat(queries).hasSizeGreaterThan(1);
        assertThat(Set.copyOf(queries)).as("쪽마다 같은 조건").hasSize(1);
        assertThat(queries.get(0)).as("상대 시각은 요청마다 움직인다").doesNotMatch(".*%22-\\d+m%22.*");
        assertThat(List.of(alm.issue(1), alm.issue(2), alm.issue(4))).allMatch(i -> i.get("title").asText().startsWith("고친"));
    }

    @Test
    void 본문의_이슈_링크는_실제로_옮긴_이슈만_바꾸고_나중에_옮기면_그때_바꾼다() {
        jira = new FakeJiraServer(JiraKind.CLOUD);
        String link = "<a href=\"" + jira.url() + "/browse/DEMO-%1$d\">DEMO-%1$d</a>";
        ObjectNode first = jira.issue("1", 1, "앞");
        jira.description(first, "<p>" + link.formatted(1) + link.formatted(2) + link.formatted(3) + link.formatted(99) + "</p>");
        jira.comment("1", "11", "mia", "Mia Krystof", "<p>" + link.formatted(2) + link.formatted(3) + "</p>");
        jira.issue("2", 2, "뒤");
        ObjectNode secured = jira.issue("3", 3, "보안");
        FakeJiraServer.fields(secured).putObject("security").put("id", "1").put("name", "임원");
        alm.key = "PAY";
        long id = readyJob();
        runAll(id, null);
        String original = jira.url() + "/browse/DEMO-";
        String body = alm.issue(1).get("description").asText();
        assertThat(body).contains("/alm/browse/PAY-1\">PAY-1<", "/alm/browse/PAY-2\">PAY-2<", original + "3\">DEMO-3<",
                original + "99\">DEMO-99<");
        assertThat(put(":comment:11", alm.comments).get("body").asText()).contains("/alm/browse/PAY-2", original + "3");
        assertThat(get("/jobs/" + id).get("progress").get("done").asLong()).isEqualTo(2);

        // 보안 이슈까지 가져오기로 하고 다시 — 앞 이슈는 바뀌지 않았어도 링크가 따라온다
        call(200, HttpMethod.PUT, "/jobs/" + id + "/credentials", object().put("token", FakeJiraServer.TOKEN));
        call(200, HttpMethod.PUT, "/jobs/" + id + "/options", object().put("securedIssues", true));
        runAll(id, "RETRY");
        assertThat(alm.issue(1).get("description").asText()).contains("/alm/browse/PAY-3\">PAY-3<", original + "99\">DEMO-99<");
        assertThat(put(":comment:11", alm.comments).get("body").asText()).contains("/alm/browse/PAY-3");
    }

    @Test
    void 감시자가_천_명을_넘어도_모두_옮긴다() {
        jira = new FakeJiraServer(JiraKind.DC);
        ObjectNode issue = jira.issue("1", 1, "공지");
        ArrayNode watchers = issue.putArray("testWatchers");
        for (int i = 1; i <= 1001; i++) {
            watchers.add(jira.user("w" + i, "감시자" + i, "w" + i + "@corp.example"));
            resolver.mapUser("w" + i, 1000 + i);
            directory.add(1000 + i, "감시자" + i, true);
        }
        ((ObjectNode) FakeJiraServer.fields(issue).get("watches")).put("watchCount", 1001);
        runAll(readyJob(), null);
        assertThat(alm.watchers.values().iterator().next()).hasSize(1001);
    }

    @Test
    void 다시_점검해서_사라진_값은_짝짓지_않아도_된다() {
        rich(JiraKind.CLOUD);
        long id = createJob();
        drain();
        assertThat(get("/jobs/" + id + "/values").get("items").toString()).contains("Closed");
        ((ObjectNode) FakeJiraServer.fields(jira.issues.get("10003")).get("status")).put("id", "31").put("name", "완료");
        post("/jobs/" + id + "/analyze", null);
        drain();
        decide(id, "STATUS", "10", "todo");
        JsonNode values = get("/jobs/" + id + "/values");
        assertThat(values.get("undecided").asInt()).isZero();
        assertThat(values.get("items").toString()).doesNotContain("Closed");
        assertThat(codes(get("/jobs/" + id + "/preflight"))).doesNotContain("VALUES_UNMAPPED");
    }

    @Test
    void 대상_프로젝트_정보를_이슈마다_다시_묻지_않는다() {
        jira = new FakeJiraServer(JiraKind.CLOUD);
        for (int i = 1; i <= 12; i++) {
            jira.issue(String.valueOf(i), i, "이슈 " + i);
        }
        long id = readyJob();
        post("/jobs/" + id + "/run", object());
        alm.projectReads.set(0);
        drain();
        assertThat(alm.issues).hasSize(12);
        assertThat(alm.projectReads.get()).isLessThanOrEqualTo(2);
    }

    @Test
    void 점유를_잃은_워커는_작업을_멈추지_못한다() {
        rich(JiraKind.CLOUD);
        long id = readyJob();
        post("/jobs/" + id + "/run", object());
        JiraImportStore.IssueRow late = store.claimIssue(java.time.Duration.ofMinutes(5)).orElseThrow();
        jdbc.update("UPDATE jira_import_issue SET claim_token = gen_random_uuid() WHERE id = ?", late.id());
        assertThat(store.stopByIssue(late, "JIRA_AUTH")).isFalse();
        assertThat(get("/jobs/" + id).get("status").asText()).isEqualTo("RUNNING");

        jdbc.update("UPDATE jira_import_job SET phase = 'RELATIONS' WHERE id = ?", id);
        JiraImportStore.Job step = store.claimStep(java.time.Duration.ofMinutes(5)).orElseThrow();
        jdbc.update("UPDATE jira_import_job SET lease_token = gen_random_uuid() WHERE id = ?", id);
        assertThat(store.stopByStep(step, "PAUSED", "X")).isFalse();
        assertThat(get("/jobs/" + id).get("status").asText()).isEqualTo("RUNNING");

        jdbc.update("UPDATE jira_import_job SET lease_token = ? WHERE id = ?", step.leaseToken(), id);
        assertThat(store.stopByStep(step, "PAUSED", "X")).isTrue();
        assertThat(get("/jobs/" + id).get("status").asText()).isEqualTo("PAUSED");
    }

    @Test
    void 구성원_서비스가_거부하면_되풀이하지_않고_멈춘다() {
        rich(JiraKind.CLOUD);
        resolver.mapUser("mia.krystof", MIA);
        directory.refused = true;
        long id = createJob();
        drain();
        JsonNode job = get("/jobs/" + id);
        assertThat(job.get("status").asText()).isEqualTo("FAILED");
        assertThat(job.get("errorCode").asText()).isEqualTo("ORG_REJECTED");
        ObjectNode person = object();
        person.putArray("items").addObject().put("kind", "USER").put("sourceId", "jun").put("target", "42");
        call(403, HttpMethod.PUT, "/jobs/" + id + "/values", person);
    }
}
