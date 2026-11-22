package com.platform.migrationservice.migration.notion.api;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

/**
 * 노션 API 클라이언트 설정. 잡마다 토큰이 달라 빈이 아니라 값 객체로 만든다.
 *
 * @param baseUrl             {@code https://api.notion.com}(테스트는 가짜 서버). 경로는 여기에 고정 접미사로만 붙인다(SSRF)
 * @param token               통합 토큰 — 로그·예외·DTO에 싣지 않는다
 * @param notionVersion       {@code Notion-Version} 헤더. {@link #PINNED_VERSION} 고정 — 정규화기 스냅샷 버전과 같아야 한다
 * @param requestsPerSecond   원본 예산(기본 2.5, 상한 3 — 기획 §C-5). 분산 예산은 {@link NotionRequestBudget}이 담당
 * @param maxInPlaceRetries   429/529/5xx를 그 자리에서 기다렸다 다시 부르는 횟수. 넘으면 예외로 올려 원장이 THROTTLED로 미룬다
 * @param maxRetryAfter       그 자리에서 기다릴 최대 시간. Retry-After가 이보다 길면 바로 THROTTLED로 올린다
 * @param requestTimeout      요청 하나의 타임아웃
 * @param fileHostSuffixes    파일 다운로드를 허용하는 호스트 접미사(노션 S3 서명 URL). 응답이 준 URL을 따라가는 유일한 예외라 목록으로 묶는다
 */
public record NotionApiSettings(
        URI baseUrl,
        String token,
        String notionVersion,
        double requestsPerSecond,
        int maxInPlaceRetries,
        Duration maxRetryAfter,
        Duration requestTimeout,
        List<String> fileHostSuffixes) {

    /**
     * 고정 API 버전. 2025-09-03에 데이터베이스가 여러 data source를 담는 컨테이너가 됐고(질의는
     * {@code /v1/data_sources/{id}/query}), 2026-03-11은 {@code archived}→{@code in_trash},
     * {@code transcription}→{@code meeting_notes} 이름 변경이다(developers.notion.com/page/changelog).
     * 기존 {@code NotionPageSnapshotNormalizer.NOTION_API_VERSION}과 같은 값이다.
     */
    public static final String PINNED_VERSION = "2026-03-11";
    public static final double DEFAULT_RPS = 2.5;
    public static final double MAX_RPS = 3.0;
    public static final List<String> DEFAULT_FILE_HOSTS = List.of(
            ".amazonaws.com", ".notion-static.com", ".notion.so", ".notionusercontent.com");

    public NotionApiSettings {
        if (baseUrl == null || baseUrl.getScheme() == null || baseUrl.getHost() == null) {
            throw new IllegalArgumentException("baseUrl is required");
        }
        String scheme = baseUrl.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !scheme.equals("http")) {
            throw new IllegalArgumentException("baseUrl must be http(s)");
        }
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException("token is required");
        }
        if (notionVersion == null || notionVersion.isBlank()) {
            notionVersion = PINNED_VERSION;
        }
        if (requestsPerSecond <= 0 || requestsPerSecond > MAX_RPS) {
            throw new IllegalArgumentException("requestsPerSecond must be in (0, " + MAX_RPS + "]");
        }
        if (maxInPlaceRetries < 0) {
            throw new IllegalArgumentException("maxInPlaceRetries must be >= 0");
        }
        maxRetryAfter = maxRetryAfter == null ? Duration.ofSeconds(60) : maxRetryAfter;
        requestTimeout = requestTimeout == null ? Duration.ofSeconds(30) : requestTimeout;
        fileHostSuffixes = fileHostSuffixes == null ? DEFAULT_FILE_HOSTS : List.copyOf(fileHostSuffixes);
    }

    public static NotionApiSettings defaults(URI baseUrl, String token) {
        return new NotionApiSettings(baseUrl, token, PINNED_VERSION, DEFAULT_RPS, 3,
                Duration.ofSeconds(60), Duration.ofSeconds(30), DEFAULT_FILE_HOSTS);
    }

    /** 토큰이 toString으로 새지 않게 가린다. */
    @Override
    public String toString() {
        return "NotionApiSettings[baseUrl=" + baseUrl + ", notionVersion=" + notionVersion
                + ", rps=" + requestsPerSecond + "]";
    }
}
