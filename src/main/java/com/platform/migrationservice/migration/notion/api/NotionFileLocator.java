package com.platform.migrationservice.migration.notion.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.platform.migrationservice.migration.notion.export.NotionExportIds;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 노션 호스팅 파일의 <b>위치</b> — URL이 아니다. 파일 URL은 1시간 뒤 만료되고 "캐시하거나 정적으로
 * 참조하지 말라"고 노션이 명시한다(file-object). 원장(blob locator)에는 이 문자열을 싣고, 전송 직전에
 * {@link NotionFileSourceResolver}가 블록·속성을 다시 조회해 새 URL을 받는다.
 *
 * <ul>
 *   <li>블록 파일: {@code notion-file:block=<blockId>;page=<pageId>}</li>
 *   <li>페이지 속성(files 타입): {@code notion-file:page=<pageId>;property=<propertyId>;index=<n>}</li>
 * </ul>
 *
 * @param pageId     파일이 속한 페이지
 * @param blockId    블록 파일이면 블록 id, 속성이면 null
 * @param propertyId 속성 파일이면 속성 id(노션이 주는 짧은 id, URL 인코딩된 문자열일 수 있다)
 * @param index      속성 안 몇 번째 파일인가
 * @param name       표시 이름(파일명 대용·로그 금지 아님 — 본문 일부가 아니라 메타데이터)
 */
public record NotionFileLocator(String pageId, String blockId, String propertyId, int index, String name) {

    private static final String PREFIX = "notion-file:";
    /** 파일을 담는 블록 타입 — 그 블록 본문의 {@code type}이 file이면 노션 호스팅. */
    static final Set<String> FILE_BLOCKS = Set.of("image", "file", "pdf", "video", "audio");

    public boolean isBlock() {
        return blockId != null;
    }

    public String toLocatorString() {
        if (isBlock()) {
            return PREFIX + "block=" + blockId + ";page=" + (pageId == null ? "" : pageId);
        }
        return PREFIX + "page=" + pageId + ";property=" + propertyId + ";index=" + index;
    }

    public static NotionFileLocator parse(String value) {
        if (value == null || !value.startsWith(PREFIX)) {
            throw new IllegalArgumentException("not a notion file locator");
        }
        String page = null;
        String block = null;
        String property = null;
        int index = 0;
        for (String pair : value.substring(PREFIX.length()).split(";")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException("malformed locator");
            }
            String raw = pair.substring(eq + 1);
            switch (pair.substring(0, eq)) {
                case "page" -> page = raw.isBlank() ? null : raw;
                case "block" -> block = raw;
                case "property" -> property = raw;
                case "index" -> index = Integer.parseInt(raw);
                default -> throw new IllegalArgumentException("unknown locator field");
            }
        }
        if (block != null) {
            return new NotionFileLocator(page, NotionApiClient.id(block), null, 0, null);
        }
        if (page == null || property == null || property.isBlank() || index < 0) {
            throw new IllegalArgumentException("incomplete locator");
        }
        return new NotionFileLocator(NotionApiClient.id(page), null, property, index, null);
    }

    /** 블록이 노션 호스팅 파일을 담으면 위치를. 외부 URL·file_upload 블록은 비어 있다. */
    public static Optional<NotionFileLocator> fromBlock(String pageId, JsonNode block) {
        String type = block.path("type").asText("");
        if (!FILE_BLOCKS.contains(type)) {
            return Optional.empty();
        }
        JsonNode body = block.path(type);
        if (!"file".equals(body.path("type").asText(""))) {
            return Optional.empty();
        }
        String id = NotionExportIds.canonical(block.path("id").asText("")).orElse(null);
        if (id == null) {
            return Optional.empty();
        }
        String name = body.path("name").asText("");
        if (name.isBlank()) {
            // 이미지·파일 블록은 name이 흔히 비어 있다 — 서명 URL 경로의 파일명을 이름으로만 쓴다(URL은 저장하지 않는다)
            name = fileNameFromUrl(body.path("file").path("url").asText(""));
        }
        return Optional.of(new NotionFileLocator(pageId, id, null, 0, name.isBlank() ? null : name));
    }

    /** URL 경로의 마지막 세그먼트(퍼센트 디코딩). 쿼리(서명)는 버린다. 못 읽으면 빈 문자열. */
    static String fileNameFromUrl(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        try {
            String path = java.net.URI.create(url.replace(" ", "%20")).getPath();
            if (path == null) {
                return "";
            }
            String last = path.substring(path.lastIndexOf('/') + 1);
            return java.net.URLDecoder.decode(last.replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8)
                    .replaceAll("[\\\\/\\r\\n]", "").trim();
        } catch (IllegalArgumentException exception) {
            return "";
        }
    }

    /** 이름이 없을 때 위치에서 만든 안정적인 이름 — 블록 id·속성·순번은 한 잡 안에서 유일하다. */
    public String fallbackName() {
        if (isBlock()) {
            return "file-" + blockId.replace("-", "").substring(0, 12);
        }
        String property = propertyId == null ? "p" : propertyId.replaceAll("[^A-Za-z0-9]", "");
        return "file-" + (property.isBlank() ? "p" : property) + "-" + index;
    }

    /** 페이지 속성 중 files 타입의 노션 호스팅 파일들. */
    public static List<NotionFileLocator> fromPageProperties(JsonNode page) {
        List<NotionFileLocator> result = new ArrayList<>();
        String pageId = NotionExportIds.canonical(page.path("id").asText("")).orElse(null);
        if (pageId == null) {
            return result;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = page.path("properties").fields();
        while (fields.hasNext()) {
            JsonNode property = fields.next().getValue();
            if (!"files".equals(property.path("type").asText(""))) {
                continue;
            }
            JsonNode files = property.path("files");
            for (int index = 0; index < files.size(); index++) {
                JsonNode file = files.get(index);
                if ("file".equals(file.path("type").asText(""))) {
                    result.add(new NotionFileLocator(pageId, null, property.path("id").asText(""), index,
                            file.path("name").asText(null)));
                }
            }
        }
        return result;
    }
}
