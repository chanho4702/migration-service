package com.platform.migrationservice.jira;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JiraCredentialsTest {

    private static String instance(String url) {
        return JiraCredentials.instance(new JiraCredentials(JiraKind.DC, url, null, "t").baseUrl());
    }

    @Test
    void 다른_사이트는_다른_이름이다() {
        Set<String> names = List.of("https://corp.example/jira/a", "https://corp.example/jira_a", "https://corp.example/jira.a",
                        "https://corp.example/jira/A", "https://corp.example", "https://corp.example:8443", "https://corp-8443.example",
                        "http://localhost", "https://localhost").stream()
                .map(JiraCredentialsTest::instance).collect(Collectors.toSet());
        assertThat(names).hasSize(9);
    }

    @Test
    void 같은_사이트는_적는_모양이_달라도_같은_이름이다() {
        assertThat(Set.of(instance("https://corp.example/jira"))).containsOnly(instance("https://CORP.example:443/jira/"));
    }

    @Test
    void 이름은_짧고_헤더에_실을_수_있는_글자뿐이다() {
        String name = instance("https://" + "a".repeat(60) + "." + "b".repeat(60) + ".example/" + "%ED%95%9C".repeat(40));
        assertThat(name).hasSizeLessThanOrEqualTo(120).matches("[\\x21-\\x7e]+");
    }

    @Test
    void 평문_주소는_내_컴퓨터와_설치에서_연_사내_Jira만_된다() {
        for (JiraKind kind : JiraKind.values()) {
            assertThatThrownBy(() -> new JiraCredentials(kind, "http://jira.corp.example", "a@b.c", "t").requireTransport(false))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("https");
            assertThat(new JiraCredentials(kind, "http://127.0.0.1:8080", "a@b.c", "t").requireTransport(false).baseUrl())
                    .startsWith("http://");
        }
        assertThat(new JiraCredentials(JiraKind.DC, "http://jira.corp.example", null, "t").requireTransport(true).baseUrl())
                .isEqualTo("http://jira.corp.example");
        // 클라우드는 옵션을 켜도 https만
        assertThatThrownBy(() -> new JiraCredentials(JiraKind.CLOUD, "http://acme.atlassian.net", "a@b.c", "t").requireTransport(true))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("https");
    }
}
