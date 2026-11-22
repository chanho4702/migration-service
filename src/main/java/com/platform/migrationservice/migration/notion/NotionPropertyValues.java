package com.platform.migrationservice.migration.notion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.ir.DocumentIrMarkdownWriter;

import java.util.Iterator;
import java.util.function.Supplier;

/**
 * 노션 API 페이지 속성 값(타입별 JSON) → IR 인라인 노드. {@code :::properties} 표와 데이터베이스 표의
 * 셀이 같은 규칙을 쓴다.
 *
 * <p>select·status·multi_select는 {@code :status[이름]{.appearance}} 배지(wiki-front {@code lib/properties.ts}의
 * plainValue가 이름만 뽑는다), relation은 {@code notion-page:} 링크(W5가 위키 링크로), url·email은 링크.
 * formula·rollup은 계산 결과 문자열만 남긴다 — 수식 자체는 옮길 곳이 없다.</p>
 */
public final class NotionPropertyValues {

    private final ObjectMapper objectMapper;
    private final Supplier<String> ids;

    public NotionPropertyValues(ObjectMapper objectMapper, Supplier<String> ids) {
        this.objectMapper = objectMapper;
        this.ids = ids;
    }

    /** 속성 하나 → 인라인 노드 배열(빈 값이면 빈 배열). */
    public ArrayNode inline(JsonNode property) {
        ArrayNode out = objectMapper.createArrayNode();
        String type = property.path("type").asText("");
        JsonNode value = property.path(type);
        switch (type) {
            case "title", "rich_text" -> value.forEach(segment -> text(out, plain(segment)));
            case "number" -> {
                if (value.isNumber()) {
                    text(out, value.asText());
                }
            }
            case "select", "status" -> {
                if (value.isObject()) {
                    status(out, value);
                }
            }
            case "multi_select" -> value.forEach(option -> status(out, option));
            case "date" -> {
                if (value.isObject()) {
                    String start = value.path("start").asText("");
                    String end = value.path("end").asText("");
                    text(out, end.isBlank() || "null".equals(end) ? start : start + " → " + end);
                }
            }
            case "people" -> {
                int index = 0;
                for (JsonNode person : value) {
                    if (index++ > 0) {
                        text(out, ", ");
                    }
                    mention(out, person);
                }
            }
            case "created_by", "last_edited_by" -> mention(out, value);
            case "checkbox" -> text(out, value.asBoolean(false) ? "예" : "아니요");
            case "url" -> link(out, value.asText(""), value.asText(""));
            case "email" -> link(out, value.asText(""), value.asText("").isBlank() ? "" : "mailto:" + value.asText(""));
            case "phone_number", "created_time", "last_edited_time" -> text(out, value.isNull() ? "" : value.asText(""));
            case "files" -> {
                int index = 0;
                for (JsonNode file : value) {
                    if (index++ > 0) {
                        text(out, ", ");
                    }
                    text(out, file.path("name").asText("파일"));
                }
            }
            case "relation" -> {
                int index = 0;
                for (JsonNode relation : value) {
                    String id = relation.path("id").asText("");
                    if (id.isBlank()) {
                        continue;
                    }
                    if (index++ > 0) {
                        text(out, ", ");
                    }
                    ObjectNode link = node("pageLink");
                    ObjectNode attrs = link.putObject("attrs");
                    attrs.put("label", id);
                    attrs.putObject("target").put("href", NotionPageReference.tempTarget(id));
                    out.add(link);
                }
            }
            case "formula" -> formula(out, value);
            case "rollup" -> rollup(out, value);
            case "unique_id" -> {
                if (value.path("number").isNumber()) {
                    String prefix = value.path("prefix").asText("");
                    text(out, (prefix.isBlank() || "null".equals(prefix) ? "" : prefix + "-") + value.path("number").asText());
                }
            }
            case "verification" -> text(out, value.path("state").asText(""));
            default -> {
                // button 등 값이 없는 타입·모르는 타입 — 비워 둔다(호출자가 이슈를 단다)
            }
        }
        return out;
    }

    /** 속성 이름 → 속성 값, 제목 속성 제외 순서 보존. */
    public static Iterator<java.util.Map.Entry<String, JsonNode>> properties(JsonNode page) {
        return page.path("properties").fields();
    }

    private void formula(ArrayNode out, JsonNode value) {
        String type = value.path("type").asText("");
        JsonNode result = value.path(type);
        if ("date".equals(type) && result.isObject()) {
            text(out, result.path("start").asText(""));
        } else if (!result.isMissingNode() && !result.isNull()) {
            text(out, "boolean".equals(type) ? (result.asBoolean() ? "예" : "아니요") : result.asText(""));
        }
    }

    private void rollup(ArrayNode out, JsonNode value) {
        String type = value.path("type").asText("");
        JsonNode result = value.path(type);
        if ("array".equals(type)) {
            int index = 0;
            for (JsonNode item : result) {
                if (index++ > 0) {
                    text(out, ", ");
                }
                ArrayNode nested = inline(item);
                out.addAll(nested);
            }
        } else if ("date".equals(type) && result.isObject()) {
            text(out, result.path("start").asText(""));
        } else if (!result.isMissingNode() && !result.isNull()) {
            text(out, result.asText(""));
        }
    }

    private void status(ArrayNode out, JsonNode option) {
        String name = option.path("name").asText("");
        if (name.isBlank()) {
            return;
        }
        if (!out.isEmpty()) {
            text(out, " ");
        }
        ObjectNode text = node("text");
        text.put("text", name);
        text.putObject("attrs").put("statusAppearance", appearance(option.path("color").asText("default")));
        out.add(text);
    }

    private void mention(ArrayNode out, JsonNode person) {
        String name = person.path("name").asText("");
        if (name.isBlank()) {
            name = person.path("person").path("email").asText("");
        }
        if (name.isBlank()) {
            return;
        }
        ObjectNode mention = node("mention");
        ObjectNode attrs = mention.putObject("attrs");
        attrs.put("label", name);
        attrs.put("mentionType", "user");
        if (person.path("id").isTextual()) {
            attrs.put("externalObjectId", person.path("id").asText());
        }
        out.add(mention);
    }

    private void link(ArrayNode out, String label, String href) {
        if (label == null || label.isBlank() || "null".equals(label)) {
            return;
        }
        ObjectNode text = node("text");
        text.put("text", label);
        String lower = href.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("mailto:")) {
            text.putArray("marks").addObject().put("type", "link").putObject("attrs").put("href", href);
        }
        out.add(text);
    }

    private void text(ArrayNode out, String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        ObjectNode text = node("text");
        text.put("text", value);
        out.add(text);
    }

    private ObjectNode node(String type) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("id", ids.get());
        node.put("type", type);
        return node;
    }

    private static String plain(JsonNode segment) {
        if (segment.path("plain_text").isTextual()) {
            return segment.path("plain_text").textValue();
        }
        return segment.path("text").path("content").asText("");
    }

    /** 노션 색 → 상태 배지 appearance(remarkStatus.ts의 다섯 값). */
    public static String appearance(String color) {
        String base = color == null ? "default" : color.replace("_background", "");
        String value = switch (base) {
            case "green" -> "success";
            case "blue" -> "info";
            case "yellow", "orange", "brown" -> "warning";
            case "red", "pink" -> "danger";
            default -> "neutral";
        };
        return DocumentIrMarkdownWriter.STATUS_APPEARANCES.contains(value) ? value : "neutral";
    }
}
