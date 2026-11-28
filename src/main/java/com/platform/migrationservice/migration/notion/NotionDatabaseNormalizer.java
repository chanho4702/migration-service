package com.platform.migrationservice.migration.notion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.ir.DocumentIrValidator;
import com.platform.migrationservice.migration.model.MigrationIssueSeverity;
import com.platform.migrationservice.migration.model.MigrationObjectMapping;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.normalization.MigrationNormalizationIssue;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 노션 API 데이터베이스 → Document IR. 데이터베이스 하나가 위키 문서 하나가 되고, data source마다 GFM 표가
 * 하나씩 생긴다(행 = data source 질의 결과의 페이지). 제목 열은 행 페이지 링크({@code notion-page:})이고,
 * 나머지 열은 {@link NotionPropertyValues} 규칙(상태 배지·멘션·링크)을 따른다.
 *
 * <p>HTML 내보내기의 DB 표(기본 보기 하나)와 같은 모양이다 — 같은 워크스페이스를 내보내기로 1차, API로 델타
 * 할 때 문서가 갑자기 다른 꼴로 바뀌지 않게. 필터·정렬·다른 보기는 옮기지 않는다(INFO 이슈).</p>
 *
 * <p>입력 스냅샷: {@code {"database": <retrieve database>, "sources": [{"id", "name", "schema": <data source>,
 * "rows": [<page>…], "truncated": bool}]}}.</p>
 */
@Component
public final class NotionDatabaseNormalizer {

    private final ObjectMapper objectMapper;
    private final DocumentIrValidator validator;

    public NotionDatabaseNormalizer(ObjectMapper objectMapper, DocumentIrValidator validator) {
        this.objectMapper = objectMapper;
        this.validator = validator;
    }

    public NotionNormalizationResult normalize(JsonNode snapshot, String sourceInstanceId, Instant capturedAt,
                                               String sourceChecksum, String payloadRef) {
        JsonNode database = snapshot.path("database");
        String databaseId = database.path("id").asText("");
        if (databaseId.isBlank()) {
            throw new NotionNormalizationException(NotionNormalizationCode.INVALID_SNAPSHOT, "/database/id");
        }
        List<MigrationNormalizationIssue> issues = new ArrayList<>();
        int[] counter = {0};
        NotionPropertyValues values = new NotionPropertyValues(objectMapper, () -> "n" + (++counter[0]));

        ArrayNode content = objectMapper.createArrayNode();
        JsonNode sources = snapshot.path("sources");
        for (JsonNode source : sources) {
            if (sources.size() > 1) {
                ObjectNode heading = node("heading", counter);
                heading.putObject("attrs").put("level", 2);
                heading.putArray("content").add(text(source.path("name").asText("데이터 원본"), counter));
                content.add(heading);
            }
            content.add(table(source, values, counter));
            if (source.path("capped").asBoolean(false)) {
                ObjectNode note = node("paragraph", counter);
                note.putArray("content").add(text("표에는 앞 " + source.path("rows").size()
                        + "행만 담았습니다 — 나머지 행은 이 문서의 하위 문서로 옮겨졌습니다.", counter));
                content.add(note);
            }
            if (source.path("truncated").asBoolean(false)) {
                issues.add(new MigrationNormalizationIssue(MigrationIssueSeverity.WARNING,
                        "NOTION_DATA_SOURCE_TRUNCATED", "/sources/" + source.path("id").asText()));
            }
        }
        issues.add(new MigrationNormalizationIssue(MigrationIssueSeverity.INFO, "NOTION_DATABASE_VIEW_FLATTENED",
                "/database/" + databaseId));

        String title = plain(database.path("title"));
        if (title.isBlank()) {
            title = "Untitled";
        }
        if (title.codePointCount(0, title.length()) > 255) {
            title = title.substring(0, title.offsetByCodePoints(0, 255));
        }
        ObjectNode document = objectMapper.createObjectNode();
        document.put("schemaVersion", 1);
        document.put("documentId", "notion:" + MigrationObjectMapping.sourceKeyFor(
                MigrationProvider.NOTION, sourceInstanceId, databaseId));
        document.put("title", title);
        ObjectNode sourceMeta = document.putObject("source");
        sourceMeta.put("provider", "notion");
        sourceMeta.put("instanceId", sourceInstanceId);
        sourceMeta.put("objectId", databaseId);
        if (database.hasNonNull("last_edited_time")) {
            sourceMeta.put("sourceVersion", database.path("last_edited_time").asText());
        }
        sourceMeta.put("capturedAt", capturedAt.toString());
        sourceMeta.put("checksum", sourceChecksum);
        sourceMeta.put("payloadRef", payloadRef);
        document.putArray("assets");
        ObjectNode root = document.putObject("root");
        root.put("id", "root");
        root.put("type", "doc");
        root.set("content", content);
        validator.validate(document);
        return new NotionNormalizationResult(document, issues);
    }

    private ObjectNode table(JsonNode source, NotionPropertyValues values, int[] counter) {
        // 열 순서: 제목 속성 먼저, 나머지는 스키마 순서(노션 응답의 키 순서)
        List<String> columns = new ArrayList<>();
        String titleColumn = null;
        Iterator<Map.Entry<String, JsonNode>> schema = source.path("schema").path("properties").fields();
        while (schema.hasNext()) {
            Map.Entry<String, JsonNode> property = schema.next();
            if ("title".equals(property.getValue().path("type").asText())) {
                titleColumn = property.getKey();
            } else {
                columns.add(property.getKey());
            }
        }
        // 스키마에 없는데 행에 있는 속성도 열로 — 스키마 응답이 잘려도 값이 사라지지 않게
        for (JsonNode page : source.path("rows")) {
            Iterator<Map.Entry<String, JsonNode>> fields = page.path("properties").fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if ("title".equals(field.getValue().path("type").asText())) {
                    if (titleColumn == null) {
                        titleColumn = field.getKey();
                    }
                } else if (!columns.contains(field.getKey())) {
                    columns.add(field.getKey());
                }
            }
        }
        if (titleColumn == null) {
            titleColumn = "이름";
        }
        ObjectNode table = node("table", counter);
        ArrayNode rows = table.putArray("content");
        ObjectNode header = node("tableRow", counter);
        ArrayNode headerCells = header.putArray("content");
        headerCells.add(cell("tableHeader", textArray(titleColumn, counter), counter));
        for (String column : columns) {
            headerCells.add(cell("tableHeader", textArray(column, counter), counter));
        }
        rows.add(header);
        for (JsonNode page : source.path("rows")) {
            ObjectNode row = node("tableRow", counter);
            ArrayNode cells = row.putArray("content");
            String rowId = page.path("id").asText("");
            JsonNode titleProperty = findTitle(page);
            String label = titleProperty == null ? "" : plain(titleProperty.path("title"));
            ArrayNode titleInline = objectMapper.createArrayNode();
            if (!rowId.isBlank()) {
                ObjectNode link = node("pageLink", counter);
                ObjectNode attrs = link.putObject("attrs");
                attrs.put("label", label.isBlank() ? "Untitled" : label);
                attrs.putObject("target").put("href", NotionPageReference.tempTarget(rowId));
                titleInline.add(link);
            }
            cells.add(cell("tableCell", titleInline, counter));
            for (String column : columns) {
                JsonNode property = page.path("properties").path(column);
                cells.add(cell("tableCell", property.isMissingNode() ? objectMapper.createArrayNode()
                        : values.inline(property), counter));
            }
            rows.add(row);
        }
        return table;
    }

    private static JsonNode findTitle(JsonNode page) {
        for (JsonNode property : page.path("properties")) {
            if ("title".equals(property.path("type").asText())) {
                return property;
            }
        }
        return null;
    }

    private ObjectNode cell(String type, ArrayNode inline, int[] counter) {
        ObjectNode cell = node(type, counter);
        ObjectNode paragraph = node("paragraph", counter);
        paragraph.set("content", inline);
        cell.putArray("content").add(paragraph);
        return cell;
    }

    private ArrayNode textArray(String value, int[] counter) {
        ArrayNode array = objectMapper.createArrayNode();
        array.add(text(value, counter));
        return array;
    }

    private ObjectNode text(String value, int[] counter) {
        ObjectNode text = node("text", counter);
        text.put("text", value);
        return text;
    }

    private ObjectNode node(String type, int[] counter) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("id", "n" + (++counter[0]));
        node.put("type", type);
        return node;
    }

    private static String plain(JsonNode richText) {
        StringBuilder out = new StringBuilder();
        for (JsonNode segment : richText) {
            out.append(segment.path("plain_text").isTextual() ? segment.path("plain_text").asText()
                    : segment.path("text").path("content").asText(""));
        }
        return out.toString();
    }
}
