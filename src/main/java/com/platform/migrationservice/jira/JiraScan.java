package com.platform.migrationservice.jira;

import com.fasterxml.jackson.databind.JsonNode;
import com.platform.migrationservice.migration.worker.MigrationStageException;

import java.util.ArrayList;
import java.util.List;

/** 검색 응답의 이슈 하나에서 세어 둘 것과 짝지을 값을 뽑는다. */
final class JiraScan {

    private JiraScan() {
    }

    static JiraImportStore.Scanned issue(JsonNode issue) {
        String id = JiraClient.text(issue, "id");
        String key = JiraClient.text(issue, "key");
        int dash = key == null ? -1 : key.lastIndexOf('-');
        if (id == null || dash < 1 || !key.substring(dash + 1).matches("[1-9]\\d{0,8}")) {
            throw MigrationStageException.permanent(JiraCodes.INVALID_RESPONSE);
        }
        JsonNode fields = issue.path("fields");
        long bytes = 0;
        long max = 0;
        JsonNode attachments = fields.path("attachment");
        for (JsonNode attachment : attachments) {
            long size = attachment.path("size").asLong(0);
            bytes += size;
            max = Math.max(max, size);
        }
        String title = JiraClient.text(fields, "summary");
        return new JiraImportStore.Scanned(id, key, Long.parseLong(key.substring(dash + 1)), cut(title == null ? key : title),
                JiraClient.text(fields, "updated"), id(type(fields)), id(status(fields)), count(fields.path("comment"), "comments"), attachments.size(), bytes,
                max, count(fields.path("worklog"), "worklogs"));
    }

    private static String id(JiraImportStore.Value value) {
        return value == null ? null : value.sourceId();
    }

    private static int count(JsonNode paged, String name) {
        return paged.path("total").asInt(paged.path(name).size());
    }

    static List<JiraImportStore.Value> values(JsonNode issue) {
        JsonNode fields = issue.path("fields");
        List<JiraImportStore.Value> found = new ArrayList<>();
        add(found, type(fields));
        add(found, status(fields));
        add(found, priority(fields));
        add(found, resolution(fields));
        for (JsonNode link : fields.path("issuelinks")) {
            add(found, linkType(link));
        }
        add(found, JiraPeople.value(fields.path("assignee")));
        add(found, JiraPeople.value(fields.path("reporter")));
        for (JsonNode attachment : fields.path("attachment")) {
            add(found, JiraPeople.value(attachment.path("author")));
        }
        for (JsonNode comment : fields.path("comment").path("comments")) {
            add(found, JiraPeople.value(comment.path("author")));
        }
        return found;
    }

    static JiraImportStore.Value type(JsonNode fields) {
        JsonNode type = fields.path("issuetype");
        return value("TYPE", type, type.path("subtask").asBoolean(false) ? "subtask" : null);
    }

    static JiraImportStore.Value status(JsonNode fields) {
        JsonNode status = fields.path("status");
        return value("STATUS", status, JiraClient.text(status.path("statusCategory"), "key"));
    }

    static JiraImportStore.Value priority(JsonNode fields) {
        JiraImportStore.Value priority = value("PRIORITY", fields.path("priority"), null);
        // 우선순위 필드를 숨긴 프로젝트도 있다. 우리는 값이 꼭 필요해 "없음"도 짝짓는다
        return priority != null ? priority : new JiraImportStore.Value("PRIORITY", JiraValueMatcher.NONE, "우선순위 없음",
                null, null, 1, null, null, null, false);
    }

    static JiraImportStore.Value resolution(JsonNode fields) {
        return value("RESOLUTION", fields.path("resolution"), null);
    }

    static JiraImportStore.Value linkType(JsonNode link) {
        return value("LINK_TYPE", link.path("type"), null);
    }

    private static JiraImportStore.Value value(String kind, JsonNode node, String detail) {
        String id = JiraClient.text(node, "id");
        String name = JiraClient.text(node, "name");
        return id == null && name == null ? null : new JiraImportStore.Value(kind, id == null ? name : id,
                name == null ? id : name, detail, null, 1, null, null, null, false);
    }

    private static void add(List<JiraImportStore.Value> found, JiraImportStore.Value value) {
        if (value != null) {
            found.add(value);
        }
    }

    static String cut(String title) {
        String clean = title.replaceAll("\\s+", " ").trim();
        return clean.length() <= 300 ? clean : clean.substring(0, 297) + "...";
    }
}
