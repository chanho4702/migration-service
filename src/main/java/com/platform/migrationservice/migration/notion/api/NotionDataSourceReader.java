package com.platform.migrationservice.migration.notion.api;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * 데이터베이스 → data source들 → 행(페이지). 2025-09-03 모델: 데이터베이스는 여러 data source를 담는
 * 컨테이너이고 행은 data source마다 질의한다 — <b>모든</b> data source를 돈다(upgrade guide).
 *
 * <p>한 장씩 읽는 커서 API라 원장 발견 체크포인트({@code migration_discovery_checkpoint})에
 * (data source id, 커서)만 저장하면 이어서 읽을 수 있다.</p>
 */
public final class NotionDataSourceReader {

    private final NotionApiClient client;

    public NotionDataSourceReader(NotionApiClient client) {
        this.client = client;
    }

    public record DataSourceRef(String id, String name) {
    }

    /**
     * @param rows       이번 장의 행(페이지 객체)
     * @param nextCursor 다음 장 커서(끝이면 null)
     * @param truncated  노션이 1만 건 상한으로 끊었다({@code query_result_limit_reached}) — 필터로 쪼개 다시 읽어야 한다
     */
    public record RowPage(List<JsonNode> rows, String nextCursor, boolean truncated) {
    }

    public List<DataSourceRef> dataSources(String databaseId) {
        JsonNode database = client.retrieveDatabase(databaseId);
        List<DataSourceRef> sources = new ArrayList<>();
        for (JsonNode source : database.path("data_sources")) {
            String id = source.path("id").asText("");
            if (!id.isBlank()) {
                sources.add(new DataSourceRef(NotionApiClient.id(id), source.path("name").asText("")));
            }
        }
        if (sources.isEmpty()) {
            throw new NotionApiException(NotionApiException.Kind.REJECTED, 0, "no_data_sources", null,
                    "database has no data_sources (Notion-Version older than 2025-09-03?)", null);
        }
        return sources;
    }

    public JsonNode schema(String dataSourceId) {
        return client.retrieveDataSource(dataSourceId);
    }

    public RowPage rows(String dataSourceId, String cursor) {
        JsonNode response = client.queryDataSource(dataSourceId, cursor, null);
        List<JsonNode> rows = new ArrayList<>();
        response.path("results").forEach(rows::add);
        String next = response.path("has_more").asBoolean(false) ? response.path("next_cursor").asText(null) : null;
        boolean truncated = "query_result_limit_reached".equals(
                response.path("request_status").path("incomplete_reason").asText(""));
        return new RowPage(rows, next == null || next.isBlank() ? null : next, truncated);
    }

    /** 전 data source의 전 행 — 소형 잡·테스트용. 대형은 {@link #rows}를 체크포인트로 돌린다. */
    public List<JsonNode> allRows(String databaseId, List<String> truncatedSources) {
        List<JsonNode> all = new ArrayList<>();
        for (DataSourceRef source : dataSources(databaseId)) {
            String cursor = null;
            do {
                RowPage page = rows(source.id(), cursor);
                all.addAll(page.rows());
                if (page.truncated() && truncatedSources != null) {
                    truncatedSources.add(source.id());
                }
                cursor = page.nextCursor();
            } while (cursor != null);
        }
        return all;
    }
}
