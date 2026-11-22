package com.platform.migrationservice.migration.notion.api;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.format.DateTimeParseException;

/**
 * 위치 → 지금 유효한 파일 URL. 전송 직전에 부른다(포트 — 엔진의 blob 전송기가 의존한다).
 */
public interface NotionFileSourceResolver {

    NotionFileSource resolve(NotionFileLocator locator);

    /**
     * @param url        서명 URL(노션 호스팅) 또는 외부 URL
     * @param expiresAt  만료 시각(외부면 null)
     * @param external   외부 URL 파일인가 — 받지 않고 링크로 남긴다(SSRF·라이선스)
     * @param name       표시 이름
     */
    record NotionFileSource(String url, Instant expiresAt, boolean external, String name) {
        @Override
        public String toString() {
            // 서명 URL은 1시간짜리 자격증명이다 — 로그에 찍지 않는다.
            return "NotionFileSource[external=" + external + ", expiresAt=" + expiresAt + "]";
        }
    }

    /** 노션 API로 블록·속성을 다시 조회하는 기본 구현. */
    final class Api implements NotionFileSourceResolver {
        private final NotionApiClient client;

        public Api(NotionApiClient client) {
            this.client = client;
        }

        @Override
        public NotionFileSource resolve(NotionFileLocator locator) {
            if (locator.isBlock()) {
                JsonNode block = client.retrieveBlock(locator.blockId());
                String type = block.path("type").asText("");
                if (!NotionFileLocator.FILE_BLOCKS.contains(type)) {
                    throw new NotionApiException(NotionApiException.Kind.REJECTED, 0, "not_a_file_block", null,
                            "block is no longer a file block", null);
                }
                return source(block.path(type), block.path(type).path("name").asText(locator.name()));
            }
            String cursor = null;
            int seen = 0;
            do {
                JsonNode response = client.retrievePageProperty(locator.pageId(), locator.propertyId(), cursor);
                JsonNode files = response.has("files") ? response.path("files") : response.path("results");
                for (JsonNode file : files) {
                    JsonNode value = file.has("files") ? file.path("files") : file;
                    if (seen == locator.index()) {
                        return source(value, value.path("name").asText(locator.name()));
                    }
                    seen++;
                }
                cursor = response.path("has_more").asBoolean(false) ? response.path("next_cursor").asText(null) : null;
            } while (cursor != null);
            throw new NotionApiException(NotionApiException.Kind.NOT_FOUND, 404, "file_index_missing", null,
                    "property file index no longer exists", null);
        }

        private static NotionFileSource source(JsonNode file, String name) {
            String type = file.path("type").asText("");
            return switch (type) {
                case "file" -> new NotionFileSource(file.path("file").path("url").asText(""),
                        parse(file.path("file").path("expiry_time").asText(null)), false, name);
                case "external" -> new NotionFileSource(file.path("external").path("url").asText(""), null, true, name);
                default -> throw new NotionApiException(NotionApiException.Kind.REJECTED, 0, "unsupported_file_type",
                        null, "file object type " + type, null);
            };
        }

        private static Instant parse(String value) {
            if (value == null) {
                return null;
            }
            try {
                return Instant.parse(value);
            } catch (DateTimeParseException exception) {
                return null;
            }
        }
    }
}
