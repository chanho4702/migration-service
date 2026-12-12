package com.platform.migrationservice.jira;

/** CLOUD는 REST v3 + 이메일·API 토큰, DC는 REST v2 + 개인 액세스 토큰. */
public enum JiraKind {
    CLOUD("/rest/api/3"), DC("/rest/api/2");

    final String api;

    JiraKind(String api) {
        this.api = api;
    }
}
