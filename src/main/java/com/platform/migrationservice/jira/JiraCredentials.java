package com.platform.migrationservice.jira;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;

/**
 * 원본 Jira 접속 정보. 주소 규칙은 컨플루언스 DC와 같다 — http(s)만, 계정 정보 금지, 쿼리·프래그먼트 제거.
 * 사내 Jira를 옮기는 기능이라 사설망 주소를 막지 않는다(전역 관리자만 부른다). 대신 우리가 만든 고정 경로만
 * 부르고 리다이렉트와 응답 속 주소를 따라가지 않는다.
 */
public record JiraCredentials(JiraKind kind, String baseUrl, String email, String token) {

    public JiraCredentials {
        if (kind == null) {
            throw new IllegalArgumentException("Jira 종류(CLOUD 또는 DC)를 고르세요");
        }
        baseUrl = normalize(baseUrl);
        token = required(token, kind == JiraKind.CLOUD ? "API 토큰을 입력하세요" : "개인 액세스 토큰을 입력하세요", 4096);
        if (kind == JiraKind.CLOUD) {
            email = required(email, "Atlassian 계정 이메일을 입력하세요", 320);
            // 클라우드는 평문으로 부를 일이 없다 — http로 적으면 토큰이 그대로 나간다
            if (baseUrl.startsWith("http://") && !loopback(baseUrl)) {
                throw new IllegalArgumentException("Jira Cloud 주소는 https여야 합니다");
            }
        } else {
            email = null;
        }
        // 헤더에 그대로 실리는 값이다 — 줄바꿈이 있으면 HttpClient 예외 문구에 값이 실릴 수 있다
        if (!token.chars().allMatch(c -> c > 0x20 && c < 0x7f)) {
            throw new IllegalArgumentException("토큰에 쓸 수 없는 문자가 있습니다");
        }
    }

    String authorization() {
        return kind == JiraKind.DC ? "Bearer " + token
                : "Basic " + Base64.getEncoder().encodeToString((email + ":" + token).getBytes(StandardCharsets.UTF_8));
    }

    /** 속도 제한 예산의 키 — 사이트 하나가 예산 하나다. */
    public String sourceRef() {
        return "jira:" + baseUrl;
    }

    static String instance(String baseUrl) {
        URI uri = URI.create(baseUrl);
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        String value = uri.getHost().toLowerCase(Locale.ROOT) + (uri.getPort() == -1 ? "" : "." + uri.getPort())
                + path.replaceAll("[^A-Za-z0-9._-]", "_");
        // ALM이 받는 키는 200자까지다 — 뒤에 종류와 id가 붙는다
        return value.length() <= 120 ? value : value.substring(0, 100) + Integer.toHexString(value.hashCode());
    }

    private static boolean loopback(String url) {
        String host = URI.create(url).getHost();
        return "127.0.0.1".equals(host) || "localhost".equals(host);
    }

    private static String normalize(String raw) {
        URI uri;
        try {
            uri = new URI(required(raw, "원본 Jira 주소를 입력하세요", 512));
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("원본 Jira 주소 형식이 올바르지 않습니다");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException("원본 Jira 주소는 http 또는 https여야 합니다");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("원본 Jira 주소에 호스트가 없습니다");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("원본 Jira 주소에 계정 정보를 넣을 수 없습니다");
        }
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return scheme + "://" + uri.getHost() + (uri.getPort() == -1 ? "" : ":" + uri.getPort()) + path;
    }

    private static String required(String value, String message, int max) {
        if (value == null || value.isBlank() || value.length() > max) {
            throw new IllegalArgumentException(message);
        }
        return value.trim();
    }

    @Override
    public String toString() {
        return "JiraCredentials[kind=" + kind + ", baseUrl=" + baseUrl + ", token=***]";
    }
}
