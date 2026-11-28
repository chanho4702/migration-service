package com.platform.migrationservice.migration.notion.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.discovery.DiscoveredItem;
import com.platform.migrationservice.migration.discovery.DiscoveryContext;
import com.platform.migrationservice.migration.discovery.MigrationDiscoverySource;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.notion.api.NotionApiClient;
import com.platform.migrationservice.migration.notion.api.NotionApiException;
import com.platform.migrationservice.migration.notion.api.NotionBlockTreeCrawler;
import com.platform.migrationservice.migration.notion.api.NotionCrawlState;
import com.platform.migrationservice.migration.notion.api.NotionDataSourceReader;
import com.platform.migrationservice.migration.notion.api.NotionSnapshotSink;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 노션 API 발견(W8 → X-2). 루트 페이지부터 계층을 따라 내려간다 — 블록 트리 안의 {@code child_page}·
 * {@code child_database}(토글·컬럼 안에 있어도), 데이터베이스는 모든 data source의 행(2025-09-03 모델).
 *
 * <h2>원장이 곧 frontier(Codex 64 #11)</h2>
 * 남은 노드 큐를 커서 JSON으로 들고 다니지 않는다 — 큐 전체를 매 항목마다 다시 쓰면 넓은 트리(행 5만 개 DB)에서
 * 힙과 커서 쓰기가 폭에 비례·제곱으로 는다. 대신 이미 원장에 담긴 항목을 id 순서로 하나씩 "펼친다"(자식을 찾아
 * 원장에 넣는다). 자식은 원장에 들어가며 더 큰 id를 받으므로 순회는 너비 우선이 된다. 커서는 크기가 일정한
 * {@code {"after": 마지막으로 다 펼친 항목 id, "partial": 펼치는 중인 항목의 진행}}이다.
 * <ul>
 *   <li>페이지: 블록 트리를 돌아 자식 id를 모으고(요청 사이마다 lease 연장), 자식마다 페이지·DB 객체를 받아
 *       (버전 = {@code last_edited_time}) {@value #BATCH}건씩 넣는다. partial = 이미 넣은 자식 수.</li>
 *   <li>데이터베이스: data source마다 행을 커서로 받아 그 장을 그대로 넣는다. partial = (data source 순번, 행 커서).</li>
 * </ul>
 * 델타 실행이면 이번 실행에서 다시 본 항목만 펼친다 — 원본 트리에서 빠진 문서의 자식을 "봤다"로 잘못 표시하지
 * 않게(삭제 감지가 그 표시를 믿는다).
 *
 * <h2>왜 search를 쓰지 않는가</h2>
 * search는 완전한 인벤토리가 아니다(색인 지연·페이지네이션 변동 — 노션 문서, Codex §3.1). 계층 순회가 정본이다.
 *
 * <h2>lease</h2>
 * 원본 요청 사이마다 {@link DiscoveryContext#keepGoing()}을 부른다(Codex 65 — 큰 페이지·DB 하나가 lease 2분을 넘길 수
 * 있다). false면 즉시 멈추고, 마지막으로 커밋한 커서에서 다른 노드가 잇는다.
 */
@Component
@ConditionalOnProperty(name = "platform.migration.notion.handlers-enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
public class NotionApiDiscoverySource implements MigrationDiscoverySource {

    static final String ROOTS = "roots";
    static final String EXPAND = "expand";
    static final int BATCH = 100;
    private static final int ROWS = 50;

    private final NotionApiClients clients;
    private final MigrationJobRepository jobs;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbc;

    @Override
    public MigrationProvider provider() {
        return MigrationProvider.NOTION;
    }

    @Override
    public void discover(DiscoveryContext context) {
        String sourceInstanceId = jobs.findById(context.jobId())
                .map(job -> job.getSourceInstanceId())
                .orElseThrow(() -> MigrationStageException.permanent(NotionIssues.SOURCE_MISSING));
        double budget = NotionApiClients.budget(jobs.findById(context.jobId())
                .map(job -> job.getOptionsJson()).orElse(null));
        NotionApiClient client = clients.client(context.source(), sourceInstanceId, budget);
        try {
            if (!context.isDone(ROOTS)) {
                roots(context, client);
            }
            if (!context.isDone(EXPAND)) {
                expand(context, client);
            }
        } catch (Stop stop) {
            // lease를 잃었거나 잡이 취소됐다 — 마지막 커서에서 잇는다
        } catch (NotionApiException exception) {
            throw NotionIssues.fromApi(exception, clients.limiter(), NotionApiClients.sourceRef(sourceInstanceId),
                    budget);
        }
    }

    private void roots(DiscoveryContext context, NotionApiClient client) {
        List<String> roots = clients.rootPageIds(context.source());
        if (roots.isEmpty()) {
            throw MigrationStageException.permanent(NotionIssues.SOURCE_INVALID);
        }
        List<DiscoveredItem> items = new ArrayList<>();
        int order = 0;
        for (String root : roots) {
            String id;
            try {
                id = NotionApiClient.id(root);
            } catch (IllegalArgumentException exception) {
                throw new MigrationStageException(NotionIssues.SOURCE_INVALID, false, exception);
            }
            check(context);
            JsonNode page = client.retrievePage(id);
            if (order == 0) {
                context.recordSourceName("노션 — " + title(page.path("properties")));
            }
            items.add(pageItem(id, page, null, order++));
        }
        context.accept(ROOTS, "done", items);
        context.markDone(ROOTS, "done");
    }

    /** 원장 항목을 id 순서로 펼친다. */
    private void expand(DiscoveryContext context, NotionApiClient client) {
        Cursor cursor = Cursor.read(objectMapper, context.cursor(EXPAND).orElse(null));
        Long deltaRun = context.cursor("delta-run").filter(value -> !value.isBlank()).map(Long::parseLong).orElse(null);
        while (true) {
            check(context);
            List<Node> nodes = nodes(context.jobId(), cursor.after(), deltaRun);
            if (nodes.isEmpty()) {
                context.markDone(EXPAND, cursor.write(objectMapper));
                return;
            }
            for (Node node : nodes) {
                Cursor.Partial partial = cursor.partial() != null && cursor.partial().item() == node.itemId()
                        ? cursor.partial() : null;
                if (node.ref().startsWith(NotionApiExtractHandler.DATABASE_REF)) {
                    expandDatabase(context, client, node, cursor.after(), partial);
                } else {
                    expandPage(context, client, node, cursor.after(), partial);
                }
                cursor = new Cursor(node.itemId(), null);
                context.accept(EXPAND, cursor.write(objectMapper), List.of());
            }
        }
    }

    private void expandPage(DiscoveryContext context, NotionApiClient client, Node node, long after,
                            Cursor.Partial partial) {
        List<String[]> children = new ArrayList<>();
        try {
            NotionBlockTreeCrawler crawler = new NotionBlockTreeCrawler(client);
            NotionCrawlState start = NotionBlockTreeCrawler.start(node.externalId());
            NotionCrawlState state = new NotionCrawlState(start.pageId(), true, start.queue(), 0, 0);
            NotionSnapshotSink sink = new NotionSnapshotSink() {
                @Override
                public void page(JsonNode ignored) {
                }

                @Override
                public void children(String parentId, JsonNode response) {
                    for (JsonNode block : response.path("results")) {
                        String type = block.path("type").asText("");
                        if ("child_page".equals(type) || "child_database".equals(type)) {
                            children.add(new String[]{NotionApiClient.id(block.path("id").asText()), type});
                        }
                    }
                }
            };
            while (!state.done()) {
                check(context);
                state = crawler.step(state, sink, 1);
            }
        } catch (NotionApiException exception) {
            if (exception.kind() == NotionApiException.Kind.NOT_FOUND) {
                // 통합 공유가 풀렸거나 지워진 페이지 — 펼칠 자식이 없다(삭제 판정은 델타의 연속 미발견 규칙이 한다)
                return;
            }
            throw exception;
        }
        int skip = partial == null ? 0 : partial.accepted();
        List<DiscoveredItem> batch = new ArrayList<>();
        for (int index = skip; index < children.size(); index++) {
            check(context);
            String[] child = children.get(index);
            DiscoveredItem item;
            try {
                item = "child_database".equals(child[1])
                        ? databaseItem(child[0], client.retrieveDatabase(child[0]), node.externalId(), index)
                        : pageItem(child[0], client.retrievePage(child[0]), node.externalId(), index);
            } catch (NotionApiException exception) {
                if (exception.kind() == NotionApiException.Kind.NOT_FOUND) {
                    continue;
                }
                throw exception;
            }
            batch.add(item);
            if (batch.size() >= BATCH) {
                context.accept(EXPAND, new Cursor(after, new Cursor.Partial(node.itemId(), index + 1, 0, null))
                        .write(objectMapper), List.copyOf(batch));
                batch.clear();
            }
        }
        if (!batch.isEmpty()) {
            context.accept(EXPAND, new Cursor(after, new Cursor.Partial(node.itemId(), children.size(), 0, null))
                    .write(objectMapper), List.copyOf(batch));
        }
    }

    private void expandDatabase(DiscoveryContext context, NotionApiClient client, Node node, long after,
                                Cursor.Partial partial) {
        JsonNode database;
        try {
            check(context);
            database = client.retrieveDatabase(node.externalId());
        } catch (NotionApiException exception) {
            if (exception.kind() == NotionApiException.Kind.NOT_FOUND) {
                return;
            }
            throw exception;
        }
        NotionDataSourceReader reader = new NotionDataSourceReader(client);
        JsonNode sources = database.path("data_sources");
        int firstSource = partial == null ? 0 : partial.source();
        // 이어 받을 때 형제 순서를 이어 센다(Codex 72 #10) — 0부터 다시 세면 남은 행이 앞 행과 같은·낮은 순번을 받는다
        int order = partial == null ? 0 : partial.accepted();
        for (int index = firstSource; index < sources.size(); index++) {
            String sourceId = NotionApiClient.id(sources.get(index).path("id").asText(""));
            String rowCursor = partial != null && index == firstSource ? partial.rowCursor() : null;
            do {
                check(context);
                NotionDataSourceReader.RowPage page = reader.rows(sourceId, rowCursor);
                List<DiscoveredItem> items = new ArrayList<>();
                for (JsonNode row : page.rows()) {
                    items.add(pageItem(NotionApiClient.id(row.path("id").asText()), row, node.externalId(), order++));
                }
                rowCursor = page.nextCursor();
                Cursor.Partial next = rowCursor == null
                        ? new Cursor.Partial(node.itemId(), order, index + 1, null)
                        : new Cursor.Partial(node.itemId(), order, index, rowCursor);
                context.accept(EXPAND, new Cursor(after, next).write(objectMapper), items);
            } while (rowCursor != null);
        }
    }

    /** 펼칠 원장 항목 — 델타면 이번 실행에서 다시 본 것만. */
    private List<Node> nodes(long jobId, long after, Long deltaRun) {
        String sql = """
                SELECT id, external_object_id, payload_ref FROM migration_item
                 WHERE job_id = ? AND id > ? AND payload_ref IS NOT NULL"""
                + (deltaRun == null ? "" : " AND last_seen_run = ?")
                + " ORDER BY id LIMIT " + ROWS;
        Object[] args = deltaRun == null ? new Object[]{jobId, after} : new Object[]{jobId, after, deltaRun};
        return jdbc.query(sql, (rs, n) -> new Node(rs.getLong(1), rs.getString(2), rs.getString(3)), args);
    }

    private static void check(DiscoveryContext context) {
        if (!context.keepGoing()) {
            throw new Stop();
        }
    }

    private static DiscoveredItem pageItem(String id, JsonNode page, String parent, Integer order) {
        String version = blankToNull(page.path("last_edited_time").asText(""));
        return new DiscoveredItem(id, version, NotionExportDiscoverySource.sha256(id + "@" + version),
                NotionApiExtractHandler.PAGE_REF + id, parent, order);
    }

    private static DiscoveredItem databaseItem(String id, JsonNode database, String parent, Integer order) {
        String version = blankToNull(database.path("last_edited_time").asText(""));
        return new DiscoveredItem(id, version, NotionExportDiscoverySource.sha256(id + "@" + version),
                NotionApiExtractHandler.DATABASE_REF + id, parent, order);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String title(JsonNode properties) {
        for (JsonNode property : properties) {
            if ("title".equals(property.path("type").asText())) {
                StringBuilder out = new StringBuilder();
                property.path("title").forEach(segment -> out.append(segment.path("plain_text").asText("")));
                return out.toString();
            }
        }
        return "Untitled";
    }

    private record Node(long itemId, String externalId, String ref) {
    }

    /** 크기가 일정한 체크포인트. */
    record Cursor(long after, Partial partial) {

        /** 펼치는 중인 항목 — 페이지면 넣은 자식 수, DB면 넣은 행 수(형제 순번)·(data source 순번, 행 커서). */
        record Partial(long item, int accepted, int source, String rowCursor) {
        }

        static Cursor read(ObjectMapper mapper, String raw) {
            if (raw == null || raw.isBlank()) {
                return new Cursor(0, null);
            }
            try {
                JsonNode node = mapper.readTree(raw);
                JsonNode partial = node.path("partial");
                return new Cursor(node.path("after").asLong(0), partial.isObject()
                        ? new Partial(partial.path("item").asLong(), partial.path("accepted").asInt(0),
                        partial.path("source").asInt(0), partial.hasNonNull("rowCursor")
                        ? partial.path("rowCursor").asText() : null)
                        : null);
            } catch (Exception exception) {
                throw new MigrationStageException(NotionIssues.SOURCE_INVALID, false, exception);
            }
        }

        String write(ObjectMapper mapper) {
            ObjectNode node = mapper.createObjectNode();
            node.put("after", after);
            if (partial != null) {
                ObjectNode p = node.putObject("partial");
                p.put("item", partial.item());
                p.put("accepted", partial.accepted());
                p.put("source", partial.source());
                if (partial.rowCursor() != null) {
                    p.put("rowCursor", partial.rowCursor());
                }
            }
            return node.toString();
        }
    }

    /** lease 상실·취소 — 흐르던 순회를 끊는다. */
    private static final class Stop extends RuntimeException {
        private Stop() {
            super(null, null, false, false);
        }
    }
}
