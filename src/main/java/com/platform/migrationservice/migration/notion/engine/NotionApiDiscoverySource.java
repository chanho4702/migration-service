package com.platform.migrationservice.migration.notion.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * 노션 API 발견(W8 → X-2). 루트 페이지부터 계층을 따라 내려간다 — 블록 트리 안의 {@code child_page}·
 * {@code child_database}(토글·컬럼 안에 있어도), 데이터베이스는 모든 data source의 행(2025-09-03 모델).
 *
 * <h2>왜 search를 쓰지 않는가</h2>
 * search는 완전한 인벤토리가 아니다(색인 지연·페이지네이션 변동 — 노션 문서, Codex §3.1). 루트 아래를 빠짐없이
 * 옮기려면 계층 순회가 정본이다. search는 델타의 보조 신호로만 쓴다(W6/W8 후속).
 *
 * <h2>체크포인트</h2>
 * 축 하나({@code tree}). 커서는 아직 안 훑은 노드 큐(JSON)다 — 페이지 하나를 원장에 넣을 때 큐를 같은
 * 트랜잭션에 남기므로, 속도 제한·노드 사망 뒤에는 그 페이지 하나만 다시 훑는다. 원본이 트리라 순환이 없고,
 * 같은 페이지가 두 번 들어와도 원장 upsert가 멱등이다.
 */
@Component
@ConditionalOnProperty(name = "platform.migration.notion.handlers-enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
public class NotionApiDiscoverySource implements MigrationDiscoverySource {

    static final String TREE = "tree";

    private final NotionApiClients clients;
    private final MigrationJobRepository jobs;
    private final ObjectMapper objectMapper;

    @Override
    public MigrationProvider provider() {
        return MigrationProvider.NOTION;
    }

    /** 큐의 노드 하나. kind = page | database. */
    public record Node(String id, String kind, String parent, Integer order) {
    }

    @Override
    public void discover(DiscoveryContext context) {
        if (context.isDone(TREE)) {
            return;
        }
        String sourceInstanceId = jobs.findById(context.jobId())
                .map(job -> job.getSourceInstanceId())
                .orElseThrow(() -> MigrationStageException.permanent(NotionIssues.SOURCE_MISSING));
        double budget = NotionApiClients.budget(jobs.findById(context.jobId())
                .map(job -> job.getOptionsJson()).orElse(null));
        NotionApiClient client = clients.client(context.source(), sourceInstanceId, budget);
        Deque<Node> queue = restore(context);
        boolean first = context.cursor(TREE).isEmpty();
        try {
            while (!queue.isEmpty()) {
                if (!context.keepGoing()) {
                    return;
                }
                Node node = queue.peekFirst();
                List<Node> children = new ArrayList<>();
                DiscoveredItem item = "database".equals(node.kind())
                        ? database(client, node, children)
                        : page(client, node, children, context, first);
                first = false;
                queue.removeFirst();
                children.forEach(queue::addLast);
                context.accept(TREE, write(queue), List.of(item));
            }
        } catch (NotionApiException exception) {
            throw NotionIssues.fromApi(exception, clients.limiter(), NotionApiClients.sourceRef(sourceInstanceId),
                    budget);
        }
        context.markDone(TREE, "[]");
    }

    private DiscoveredItem page(NotionApiClient client, Node node, List<Node> children, DiscoveryContext context,
                                boolean first) {
        JsonNode page = client.retrievePage(node.id());
        if (first) {
            context.recordSourceName("노션 — " + title(page.path("properties")));
        }
        NotionBlockTreeCrawler crawler = new NotionBlockTreeCrawler(client);
        NotionCrawlState state = NotionBlockTreeCrawler.start(node.id());
        // 페이지 객체는 이미 받았다 — 블록 트리만 돈다
        state = new NotionCrawlState(state.pageId(), true, state.queue(), 0, 0);
        NotionSnapshotSink sink = new NotionSnapshotSink() {
            @Override
            public void page(JsonNode ignored) {
            }

            @Override
            public void children(String parentId, JsonNode response) {
                for (JsonNode block : response.path("results")) {
                    String type = block.path("type").asText("");
                    if ("child_page".equals(type) || "child_database".equals(type)) {
                        children.add(new Node(NotionApiClient.id(block.path("id").asText()),
                                "child_page".equals(type) ? "page" : "database", node.id(), children.size()));
                    }
                }
            }
        };
        while (!state.done()) {
            state = crawler.step(state, sink, 50);
        }
        String version = blankToNull(page.path("last_edited_time").asText(""));
        return new DiscoveredItem(node.id(), version, NotionExportDiscoverySource.sha256(node.id() + "@" + version),
                NotionApiExtractHandler.PAGE_REF + node.id(), node.parent(), node.order());
    }

    private DiscoveredItem database(NotionApiClient client, Node node, List<Node> children) {
        JsonNode database = client.retrieveDatabase(node.id());
        NotionDataSourceReader reader = new NotionDataSourceReader(client);
        for (JsonNode ref : database.path("data_sources")) {
            String sourceId = NotionApiClient.id(ref.path("id").asText(""));
            String cursor = null;
            do {
                NotionDataSourceReader.RowPage page = reader.rows(sourceId, cursor);
                for (JsonNode row : page.rows()) {
                    children.add(new Node(NotionApiClient.id(row.path("id").asText()), "page", node.id(),
                            children.size()));
                }
                cursor = page.nextCursor();
            } while (cursor != null);
        }
        String version = blankToNull(database.path("last_edited_time").asText(""));
        return new DiscoveredItem(node.id(), version, NotionExportDiscoverySource.sha256(node.id() + "@" + version),
                NotionApiExtractHandler.DATABASE_REF + node.id(), node.parent(), node.order());
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private Deque<Node> restore(DiscoveryContext context) {
        Deque<Node> queue = new ArrayDeque<>();
        String cursor = context.cursor(TREE).orElse(null);
        if (cursor == null) {
            List<String> roots = clients.rootPageIds(context.source());
            if (roots.isEmpty()) {
                throw MigrationStageException.permanent(NotionIssues.SOURCE_INVALID);
            }
            int order = 0;
            for (String root : roots) {
                try {
                    queue.add(new Node(NotionApiClient.id(root), "page", null, order++));
                } catch (IllegalArgumentException exception) {
                    throw new MigrationStageException(NotionIssues.SOURCE_INVALID, false, exception);
                }
            }
            return queue;
        }
        try {
            for (JsonNode node : objectMapper.readTree(cursor)) {
                queue.add(objectMapper.treeToValue(node, Node.class));
            }
        } catch (Exception exception) {
            throw new MigrationStageException(NotionIssues.SOURCE_INVALID, false, exception);
        }
        return queue;
    }

    private String write(Deque<Node> queue) {
        try {
            return objectMapper.writeValueAsString(new ArrayList<>(queue));
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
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
}
