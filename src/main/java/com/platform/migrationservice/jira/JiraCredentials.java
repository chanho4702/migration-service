package com.platform.migrationservice.jira;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;

/**
 * 원본 Jira 접속 정보. 주소는 https만(루프백과, 설치 옵션으로 연 사내 Data Center는 http도), 계정 정보 금지, 쿼리·프래그먼트 제거.
 * 사내 Jira를 옮기는 기능이라 사설망 주소를 막지 않는다(전역 관리자만 부른다). 대신 우리가 만든 고정 경로만
 * 부르고 리다이렉트와 응답 속 주소를 따라가지 않는다.
 */
public record JiraCredentials(JiraKind kind, String baseUrl, String email, String token, boolean background) {

    /** 화면 요청용 — 속도 제한에 걸리면 오래 기다리지 않고 바로 알린다. 워커는 {@code background}를 켠다. */
    public JiraCredentials(JiraKind kind, String baseUrl, String email, String token) {
        this(kind, baseUrl, email, token, false);
    }

    public JiraCredentials {
        if (kind == null) {
            throw new IllegalArgumentException("Jira 종류(CLOUD 또는 DC)를 고르세요");
        }
        baseUrl = normalize(baseUrl);
        if (kind == JiraKind.CLOUD && plainText(baseUrl)) {
            throw new IllegalArgumentException("Jira Cloud 주소는 https여야 합니다");
        }
        token = required(token, kind == JiraKind.CLOUD ? "API 토큰을 입력하세요" : "개인 액세스 토큰을 입력하세요", 4096);
        if (kind == JiraKind.CLOUD) {
            email = required(email, "Atlassian 계정 이메일을 입력하세요", 320);
        } else {
            email = null;
        }
        // 헤더에 그대로 실리는 값이다 — 줄바꿈이 있으면 HttpClient 예외 문구에 값이 실릴 수 있다
        if (!token.chars().allMatch(c -> c > 0x20 && c < 0x7f)) {
            throw new IllegalArgumentException("토큰에 쓸 수 없는 문자가 있습니다");
        }
    }

    /**
     * 토큰은 다시 쓸 수 있는 값이라 기본은 사내망이라도 평문으로 내보내지 않는다. http로만 여는 사내 Jira는 설치 담당자가
     * {@code MIGRATION_JIRA_ALLOW_HTTP=true}로 명시했을 때만 받는다. 토큰을 새로 받는 모든 입구에서 부른다.
     */
    JiraCredentials requireTransport(boolean allowHttp) {
        if (!allowHttp && plainText(baseUrl)) {
            throw new IllegalArgumentException("원본 Jira 주소는 https여야 합니다 — http면 토큰이 암호화되지 않고 나갑니다. "
                    + "http로만 여는 사내 Jira라면 운영자가 MIGRATION_JIRA_ALLOW_HTTP를 켜야 합니다");
        }
        return this;
    }

    String authorization() {
        return kind == JiraKind.DC ? "Bearer " + token
                : "Basic " + Base64.getEncoder().encodeToString((email + ":" + token).getBytes(StandardCharsets.UTF_8));
    }

    /** 속도 제한 예산의 키 — 사이트 하나가 예산 하나다. */
    public String sourceRef() {
        return "jira:" + baseUrl;
    }

    /**
     * 사이트 하나의 이름 — 원본 키의 앞부분이라 서로 다른 사이트가 같은 이름을 가지면 남의 이슈를 덮는다. 사람이 알아볼 호스트에
     * 주소 전체(스킴·호스트·포트·경로)의 요약값을 붙인다. ALM이 받는 키는 200자까지고 뒤에 종류와 id가 붙는다.
     */
    static String instance(String baseUrl) {
        URI uri = URI.create(baseUrl);
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        int port = uri.getPort() != -1 ? uri.getPort() : uri.getScheme().equals("https") ? 443 : 80;
        String site = uri.getScheme() + "://" + host + ":" + port + (uri.getRawPath() == null ? "" : uri.getRawPath());
        try {
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(site.getBytes(StandardCharsets.UTF_8))).substring(0, 16);
            return (host.length() <= 80 ? host : host.substring(0, 80)) + "-" + digest;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean plainText(String url) {
        String host = URI.create(url).getHost();
        return url.startsWith("http://") && !"127.0.0.1".equals(host) && !"localhost".equals(host);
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
