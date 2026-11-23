package com.platform.migrationservice.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.fixture.synthetic.SyntheticConfluenceArchive;
import com.platform.migrationservice.migration.confluence.FakeConfluenceDcServer;
import com.platform.migrationservice.migration.confluence.restriction.FakeMigrationPrincipalResolver;
import com.platform.migrationservice.migration.worker.MigrationWorker;
import com.platform.migrationservice.permission.FakePermissionClient;
import com.platform.migrationservice.permission.SpaceAction;
import com.platform.migrationservice.support.TestLedger;
import com.platform.migrationservice.wiki.WikiImportTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static com.platform.migrationservice.TestAuth.asUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * W1 E-1 — 상태·이슈·키셋 항목·일시정지/재개·실행·비동기 발견·프리플라이트·마운트 목록 계약.
 */
@SpringBootTest(properties = {"platform.migration.dc.page-size=1", "platform.migration.dc.history-versions=0"})
@ActiveProfiles("test")
class MigrationStatusApiTest extends WikiImportTestSupport {

    private static final long ADMIN = 7L;
    private static final long GLOBAL = 9L;

    @Autowired WebApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired FakePermissionClient permissions;
    @Autowired FakeMigrationPrincipalResolver principals;
    @Autowired MigrationWorker worker;
    @Value("${platform.migration.source-dir}") String sourceDir;
    MockMvc mvc;
    FakeConfluenceDcServer dc;
    Long spaceId;

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        permissions.reset();
        principals.reset();
        TestLedger.reset(jdbc);
        wiki.reset();
        dc = new FakeConfluenceDcServer();
        spaceId = wiki.putSpace("이관 대상");
        permissions.allow(ADMIN, spaceId, SpaceAction.ADMIN);
        permissions.allowAll(GLOBAL);
    }

    @AfterEach
    void tearDown() {
        dc.stop();
    }

    @Test
    void 발견은_202로_돌아오고_상태_API로_진행을_본_뒤_키셋으로_항목을_넘긴다() throws Exception {
        long jobId = createDcJob();

        mvc.perform(post("/api/migration/{id}/discover", jobId).with(asUser(ADMIN, "Admin")))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.state").value("RUNNING"));
        JsonNode status = awaitDiscovery(jobId);
        assertThat(status.at("/discovery/state").asText()).isEqualTo("DONE");
        assertThat(status.at("/discovery/discovered").asLong()).isEqualTo(3);
        assertThat(status.at("/pages/total").asLong()).isEqualTo(3);
        assertThat(status.at("/pages/byStatus/PENDING").asLong()).isEqualTo(3);
        assertThat(status.at("/throttle/sourceRef").asText()).startsWith("dc:http://127.0.0.1");
        assertThat(status.at("/staging/limitBytes").asLong()).isPositive();

        JsonNode first = body(mvc.perform(get("/api/migration/{id}/items", jobId).param("after", "0")
                .param("limit", "2").with(asUser(ADMIN, "Admin"))).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString());
        assertThat(first.path("items")).hasSize(2);
        assertThat(first.path("total").asLong()).isEqualTo(3);
        assertThat(first.path("page").asInt()).isEqualTo(-1);
        long next = first.path("nextAfter").asLong();
        JsonNode second = body(mvc.perform(get("/api/migration/{id}/items", jobId).param("after", String.valueOf(next))
                .param("limit", "2").with(asUser(ADMIN, "Admin"))).andReturn().getResponse().getContentAsString());
        assertThat(second.path("items")).hasSize(1);
        assertThat(second.path("nextAfter").isNull()).isTrue();

        // page 방식은 앞쪽만(Codex 64 #12) — 깊은 OFFSET은 400으로 키셋을 안내한다
        mvc.perform(get("/api/migration/{id}/items", jobId).param("page", "1").param("limit", "2")
                        .with(asUser(ADMIN, "Admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1));
        mvc.perform(get("/api/migration/{id}/items", jobId).param("page", "201").param("limit", "50")
                        .with(asUser(ADMIN, "Admin")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("after")));
    }

    @Test
    void 노션_내보내기의_S3_원본은_프리플라이트와_잡_생성에서_막는다() throws Exception {
        // 노션 S3 읽기는 아직 없다(Codex 63 P1) — 만들고 시작하면 실행마다 영구 실패하므로 입구에서 막는다
        String preflight = mvc.perform(post("/api/migration/sources/preflight").with(asUser(GLOBAL, "Global"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("provider", "NOTION_EXPORT",
                                "location", Map.of("kind", "S3", "uri", "s3://exports/notion.zip")))))
                .andReturn().getResponse().getContentAsString();
        JsonNode checks = body(preflight);
        assertThat(checks.path("blocked").asBoolean()).isTrue();
        assertThat(checks.toString()).contains("SOURCE_UNSUPPORTED").doesNotContain("SOURCE_S3_NOT_PROBED");

        mvc.perform(post("/api/migration").with(asUser(ADMIN, "Admin")).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("provider", "NOTION_EXPORT",
                                "sourceInstanceId", "workspace-a", "targetSpaceId", spaceId, "mode", "IMPORT",
                                "location", Map.of("kind", "S3", "uri", "s3://exports/notion.zip")))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("S3 원본은 아직")));
        // 마운트 파트 중 하나만 S3여도 같다
        mvc.perform(post("/api/migration").with(asUser(ADMIN, "Admin")).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("provider", "NOTION_EXPORT",
                                "sourceInstanceId", "workspace-a", "targetSpaceId", spaceId, "mode", "IMPORT",
                                "location", Map.of("kind", "MOUNT", "path", "a.zip",
                                        "parts", java.util.List.of(Map.of("uri", "s3://exports/part-2.zip")))))))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 실행_중인_작업을_일시정지하고_재개하며_델타는_아직_막는다() throws Exception {
        long jobId = createDcJob();
        mvc.perform(post("/api/migration/{id}/discover", jobId).with(asUser(ADMIN, "Admin")));
        awaitDiscovery(jobId);

        mvc.perform(post("/api/migration/{id}/runs", jobId).with(asUser(ADMIN, "Admin"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"type\":\"DELTA\"}"))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/migration/{id}/runs", jobId).with(asUser(ADMIN, "Admin"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"type\":\"FULL\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RUNNING"));
        mvc.perform(post("/api/migration/{id}/pause", jobId).with(asUser(ADMIN, "Admin")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PAUSED"));
        // 일시정지 동안 워커는 아무것도 집지 않는다.
        assertThat(worker.drain(jobId, 10, Instant::now)).isZero();
        mvc.perform(get("/api/migration/{id}/status", jobId).with(asUser(ADMIN, "Admin")))
                .andExpect(jsonPath("$.status").value("PAUSED"))
                .andExpect(jsonPath("$.pausedReason").value("ADMIN"));
        mvc.perform(post("/api/migration/{id}/pause", jobId).with(asUser(ADMIN, "Admin")))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/migration/{id}/resume", jobId).with(asUser(ADMIN, "Admin")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RUNNING"));

        worker.drain(jobId, 100, Instant::now);
        mvc.perform(get("/api/migration/{id}/status", jobId).with(asUser(ADMIN, "Admin")))
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.pages.byStatus.COMPLETED").value(3));
        // 끝난 잡은 원본 토큰을 파기한다(forgetCredentials 기본 true).
        assertThat(jdbc.queryForObject("SELECT auth_token FROM migration_source WHERE job_id = ?", String.class,
                jobId)).isNull();
        mvc.perform(get("/api/migration/{id}/issues", jobId).with(asUser(ADMIN, "Admin")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.summary").isArray());
    }

    @Test
    void 프리플라이트는_아카이브를_판별하고_루트_밖_경로를_막는다() throws Exception {
        Path root = Files.createDirectories(Path.of(sourceDir));
        Path zip = root.resolve("site-backup.zip");
        SyntheticConfluenceArchive.write(zip, SyntheticConfluenceArchive.Spec.small(3));

        String ok = mvc.perform(post("/api/migration/sources/preflight").with(asUser(GLOBAL, "Global"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("provider", "CONFLUENCE_ARCHIVE",
                                "location", Map.of("kind", "MOUNT", "path", "site-backup.zip")))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode okBody = body(ok);
        assertThat(okBody.path("blocked").asBoolean()).isFalse();
        assertThat(okBody.at("/fingerprint/format").asText()).isEqualTo("CONFLUENCE_XML_EXPORT");

        String bad = mvc.perform(post("/api/migration/sources/preflight").with(asUser(GLOBAL, "Global"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("provider", "CONFLUENCE_ARCHIVE",
                                "location", Map.of("kind", "MOUNT", "path", "../../etc/passwd")))))
                .andReturn().getResponse().getContentAsString();
        JsonNode badBody = body(bad);
        assertThat(badBody.path("blocked").asBoolean()).isTrue();
        assertThat(badBody.toString()).contains("SOURCE_PATH_INVALID");

        mvc.perform(get("/api/migration/sources/archives").with(asUser(GLOBAL, "Global")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rootConfigured").value(true))
                .andExpect(jsonPath("$.entries[?(@.name == 'site-backup.zip')].type").value("FILE"));
        mvc.perform(get("/api/migration/sources/archives").param("path", "..").with(asUser(GLOBAL, "Global")))
                .andExpect(status().isBadRequest());
        // 스페이스 ADMIN만으로는 원본 점검을 못 한다(전역 관리자 전용).
        mvc.perform(get("/api/migration/sources/archives").with(asUser(ADMIN, "Admin")))
                .andExpect(status().isForbidden());
    }

    @Test
    void 아카이브_잡은_마운트_경로와_원본_식별자로_만든다() throws Exception {
        Path root = Files.createDirectories(Path.of(sourceDir));
        SyntheticConfluenceArchive.write(root.resolve("space.zip"), SyntheticConfluenceArchive.Spec.small(4));

        mvc.perform(post("/api/migration").with(asUser(ADMIN, "Admin")).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("provider", "CONFLUENCE_ARCHIVE",
                                "targetSpaceId", spaceId, "mode", "IMPORT",
                                "location", Map.of("kind", "MOUNT", "path", "space.zip")))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("원본 인스턴스 식별자")));

        String created = mvc.perform(post("/api/migration").with(asUser(ADMIN, "Admin"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("provider", "CONFLUENCE_ARCHIVE",
                                "sourceInstanceId", "wiki.example.com", "targetSpaceId", spaceId, "mode", "IMPORT",
                                "location", Map.of("kind", "MOUNT", "path", "space.zip"),
                                "options", Map.of("historyVersions", 5, "deferIndexing", true)))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long jobId = body(created).path("id").asLong();
        assertThat(jdbc.queryForObject("SELECT config_json FROM migration_source WHERE job_id = ?", String.class, jobId))
                .contains("\"kind\":\"MOUNT\"", "\"path\":\"space.zip\"");
        assertThat(jdbc.queryForObject("SELECT options_json FROM migration_job WHERE id = ?", String.class, jobId))
                .contains("\"historyVersions\":5");
    }

    private JsonNode awaitDiscovery(long jobId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        JsonNode status;
        do {
            Thread.sleep(100);
            status = body(mvc.perform(get("/api/migration/{id}/status", jobId).with(asUser(ADMIN, "Admin")))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        } while ("RUNNING".equals(status.at("/discovery/state").asText()) && System.nanoTime() < deadline);
        return status;
    }

    private long createDcJob() throws Exception {
        String response = mvc.perform(post("/api/migration").with(asUser(ADMIN, "Admin"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("provider", "CONFLUENCE_DC", "targetSpaceId", spaceId,
                                "mode", "IMPORT", "source", Map.of("baseUrl", dc.baseUrl(), "spaceKey", "ENG",
                                        "token", "pat-token")))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return body(response).path("id").asLong();
    }

    private JsonNode body(String text) throws Exception {
        return json.readTree(text);
    }
}
