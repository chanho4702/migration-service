package com.platform.migrationservice.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.permission.FakePermissionClient;
import com.platform.migrationservice.permission.SpaceAction;
import com.platform.migrationservice.support.TestLedger;
import com.platform.migrationservice.wiki.WikiImportTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.Map;

import static com.platform.migrationservice.TestAuth.asUser;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** C-8 — MIGRATION_SECRET_KEY가 비면 토큰이 필요한 잡을 만들 수 없다(평문 폴백 없음, 503). */
@SpringBootTest(properties = "platform.migration.secret-key=")
@ActiveProfiles("test")
class MigrationSecretKeyMissingTest extends WikiImportTestSupport {

    @Autowired WebApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired FakePermissionClient permissions;

    @Test
    void 비밀_키가_없으면_토큰_잡은_503이다() throws Exception {
        TestLedger.reset(jdbc);
        wiki.reset();
        permissions.reset();
        long spaceId = wiki.putSpace("대상");
        permissions.allow(7L, spaceId, SpaceAction.ADMIN);
        var mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();

        mvc.perform(post("/api/migration").with(asUser(7L, "Admin")).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("provider", "CONFLUENCE_DC", "targetSpaceId", spaceId,
                                "mode", "IMPORT", "source", Map.of("baseUrl", "https://wiki.example.com",
                                        "spaceKey", "ENG", "token", "pat")))))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("MIGRATION_SECRET_KEY")));
        org.assertj.core.api.Assertions.assertThat(
                jdbc.queryForObject("SELECT count(*) FROM migration_job", Long.class)).isZero();
    }
}
