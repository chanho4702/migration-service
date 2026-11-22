package com.platform.migrationservice.migration.dto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.migration.model.MigrationSource;

/**
 * 화면에 보여주는 원본 요약. token 필드는 없다 — 한 번 넣은 비밀은 다시 나오지 않는다(기획 P8).
 *
 * @param location             아카이브 원본 위치 요약(DC·노션 API면 null)
 * @param hasCredentials       지금 저장된 비밀이 있는가(값은 싣지 않는다)
 * @param credentialsForgotten 잡이 끝나 비밀을 파기했는가 — 델타·재시도에는 다시 넣어야 한다
 */
public record MigrationSourceSummary(String baseUrl, String spaceKey, String spaceName,
                                     int discoveredCount, Location location, boolean hasCredentials,
                                     boolean credentialsForgotten) {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** kind = MOUNT | S3, path(마운트 루트 기준) 또는 uri, 노션 멀티파트면 parts 수. */
    public record Location(String kind, String path, String uri, int parts) {
    }

    public static MigrationSourceSummary from(MigrationSource source) {
        return new MigrationSourceSummary(source.getBaseUrl(), source.getSpaceKey(),
                source.getSourceSpaceName(), source.getDiscoveredCount(), location(source.getConfigJson()),
                source.getAuthToken() != null, source.getCredentialsForgottenAt() != null);
    }

    private static Location location(String configJson) {
        if (configJson == null || configJson.isBlank()) {
            return null;
        }
        try {
            JsonNode loc = JSON.readTree(configJson).path("location");
            if (loc.isMissingNode() || !loc.isObject()) {
                return null;
            }
            return new Location(loc.path("kind").asText(null), loc.path("path").asText(null),
                    loc.path("uri").asText(null), loc.path("parts").size());
        } catch (Exception e) {
            return null;
        }
    }
}
