package com.platform.migrationservice.jira;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Duration;

@Component
public record JiraImportProperties(
        @Value("${platform.migration.jira.connect-timeout:PT10S}") Duration connectTimeout,
        @Value("${platform.migration.jira.read-timeout:PT60S}") Duration readTimeout,
        @Value("${platform.migration.jira.rate-limit:10}") double rateLimit,
        @Value("${platform.migration.jira.page-size:50}") int pageSize,
        @Value("${platform.migration.jira.threads:2}") int threads,
        @Value("${platform.migration.jira.max-attempts:8}") int maxAttempts,
        @Value("${platform.migration.jira.lease:PT2M}") Duration lease,
        @Value("${platform.migration.jira.allow-http:false}") boolean allowHttp,
        @Value("${platform.migration.alm.base-uri:http://localhost:9120}") URI almBaseUri,
        @Value("${platform.migration.alm.internal-token:}") String almToken,
        @Value("${platform.migration.alm.connect-timeout:PT10S}") Duration almConnectTimeout,
        @Value("${platform.migration.alm.request-timeout:PT60S}") Duration almRequestTimeout) {

    /** 한 JSON 응답의 상한 — 448MB 컨테이너에서 이슈 묶음 하나가 힙을 채우지 않게. */
    static final int MAX_JSON_BYTES = 12 * 1024 * 1024;

    public JiraImportProperties {
        if (pageSize < 1 || pageSize > 100) {
            throw new IllegalArgumentException("platform.migration.jira.page-size must be between 1 and 100");
        }
        if (rateLimit <= 0 || threads < 0 || maxAttempts < 1 || lease.compareTo(Duration.ofSeconds(10)) < 0) {
            throw new IllegalArgumentException("platform.migration.jira settings are invalid");
        }
        String scheme = almBaseUri == null ? null : almBaseUri.getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("ALM 주소는 http 또는 https여야 합니다");
        }
        // "신,구" 회전 목록이면 새 값만 보낸다
        String first = "";
        for (String part : almToken == null ? new String[0] : almToken.split(",")) {
            if (!part.isBlank()) {
                first = part.trim();
                break;
            }
        }
        almToken = first;
    }

    /** 토큰이 설정 덤프·로그로 새지 않게 한다. */
    @Override
    public String toString() {
        return "JiraImportProperties[almBaseUri=" + almBaseUri + ", rateLimit=" + rateLimit + ", threads=" + threads + "]";
    }
}
