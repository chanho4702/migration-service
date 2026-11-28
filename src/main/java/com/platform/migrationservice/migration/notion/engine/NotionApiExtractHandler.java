package com.platform.migrationservice.migration.notion.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.MigrationPayloadStore;
import com.platform.migrationservice.migration.discovery.DiscoveredBlob;
import com.platform.migrationservice.migration.model.MigrationPayloadKind;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.model.MigrationStage;
import com.platform.migrationservice.migration.notion.api.InMemoryNotionSnapshot;
import com.platform.migrationservice.migration.notion.api.NotionApiClient;
import com.platform.migrationservice.migration.notion.api.NotionApiException;
import com.platform.migrationservice.migration.notion.api.NotionBlockTreeCrawler;
import com.platform.migrationservice.migration.notion.api.NotionCrawlState;
import com.platform.migrationservice.migration.notion.api.NotionDataSourceReader;
import com.platform.migrationservice.migration.notion.api.NotionFileLocator;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.migration.worker.MigrationStageHandler;
import com.platform.migrationservice.migration.worker.MigrationStageIssue;
import com.platform.migrationservice.migration.worker.MigrationStageOutcome;
import com.platform.migrationservice.migration.worker.MigrationStageWork;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 노션 API EXTRACT(W8) — 페이지면 블록 트리, 데이터베이스면 모든 data source의 스키마·행을 받아 스냅샷에 담는다.
 *
 * <h2>체크포인트</h2>
 * 블록 수집은 {@link NotionBlockTreeCrawler}로 {@value #STEP_REQUESTS}요청마다 끊고, 그때마다 부분 스냅샷과
 * 수집 상태를 SNAPSHOT 페이로드({@code complete:false})에 쓴다. 속도 제한(THROTTLED)·재시도로 항목이 다시
 * 집히면 그 페이로드부터 잇는다 — 큰 페이지를 429 한 번에 처음부터 다시 긁지 않는다.
 *
 * <h2>첨부</h2>
 * 파일 URL(1시간 만료)이 아니라 위치({@code notion-file:…})를 blob 원장에 올린다. 전송 직전에
 * {@code NotionFileSourceResolver}가 블록·속성을 다시 조회한다(Codex §3.1).
 */
@Component
@ConditionalOnProperty(name = "platform.migration.notion.handlers-enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
public class NotionApiExtractHandler implements MigrationStageHandler {

    static final int STEP_REQUESTS = 10;
    static final String PAGE_REF = "notion-api:page:";
    static final String DATABASE_REF = "notion-api:database:";

    private final NotionStageSupport support;
    private final NotionApiClients clients;
    private final MigrationJobRepository jobs;

    /**
     * 데이터베이스 문서의 표에 담는 행 상한(data source마다)과 행 JSON 바이트 상한(Codex 72 #4). 행 전체 응답을
     * 한 스냅샷에 모으면 힙이 행 수에 비례한다(노션 1만 행 × 수십 KB). 표는 목차일 뿐 — 행 하나하나는 발견이 이미
     * 하위 문서로 옮기므로, 상한을 넘으면 표만 자르고 경고 이슈와 안내 문단을 남긴다.
     */
    @org.springframework.beans.factory.annotation.Value("${platform.migration.notion.database-table-rows:2000}")
    int tableRows = 2000;
    @org.springframework.beans.factory.annotation.Value("${platform.migration.notion.database-table-bytes:8388608}")
    long tableBytes = 8L * 1024 * 1024;

    @Override
    public MigrationProvider provider() {
        return MigrationProvider.NOTION;
    }

    @Override
    public MigrationStage stage() {
        return MigrationStage.EXTRACT;
    }

    @Override
    public MigrationStageOutcome handle(MigrationStageWork work) {
        MigrationSource source = support.source(work);
        double budget = NotionApiClients.budget(jobs.findById(work.jobId()).map(job -> job.getOptionsJson())
                .orElse(null));
        NotionApiClient client = clients.client(source, work.sourceInstanceId(), budget);
        String ref = work.payloadRef() == null ? "" : work.payloadRef();
        try {
            if (ref.startsWith(DATABASE_REF)) {
                return database(work, client, ref.substring(DATABASE_REF.length()));
            }
            String pageId = ref.startsWith(PAGE_REF) ? ref.substring(PAGE_REF.length()) : work.externalObjectId();
            return page(work, client, pageId);
        } catch (NotionApiException exception) {
            throw NotionIssues.fromApi(exception, clients.limiter(), NotionApiClients.sourceRef(work.sourceInstanceId()),
                    budget);
        } catch (IllegalArgumentException exception) {
            throw new MigrationStageException(NotionIssues.SOURCE_INVALID, false, exception);
        }
    }

    private MigrationStageOutcome page(MigrationStageWork work, NotionApiClient client, String pageId) {
        Optional<MigrationPayloadStore.StoredPayload> saved =
                support.payloads().read(work.itemId(), MigrationPayloadKind.SNAPSHOT);
        NotionCrawlState state;
        InMemoryNotionSnapshot snapshot;
        JsonNode previous = saved.map(payload -> support.readJson(payload.body(), NotionIssues.SNAPSHOT_INVALID))
                .orElse(null);
        if (previous != null && NotionStageSupport.API_PAGE.equals(previous.path("kind").asText())
                && !previous.path("complete").asBoolean(false) && previous.hasNonNull("crawl")) {
            state = support.objectMapper().convertValue(previous.get("crawl"), NotionCrawlState.class);
            snapshot = InMemoryNotionSnapshot.resume(support.objectMapper(), previous.path("snapshot"));
        } else {
            state = NotionBlockTreeCrawler.start(pageId);
            snapshot = new InMemoryNotionSnapshot(support.objectMapper());
        }
        NotionBlockTreeCrawler crawler = new NotionBlockTreeCrawler(client);
        while (!state.done()) {
            state = crawler.step(state, snapshot, STEP_REQUESTS);
            write(work, state.done(), state, snapshot.snapshot());
        }
        List<DiscoveredBlob> blobs = new ArrayList<>();
        java.util.Set<String> names = new java.util.HashSet<>();
        for (NotionFileLocator file : snapshot.fileLocators()) {
            String key = file.toLocatorString();
            ObjectNode locator = support.object();
            locator.put("kind", NotionBlobSourceOpeners.FILE);
            locator.put("key", key);
            locator.put("locator", key);
            String filename = NotionBlobLedger.uniqueName(names,
                    file.name() == null || file.name().isBlank() ? file.fallbackName() : file.name(),
                    file.fallbackName().substring("file-".length()));
            blobs.add(new DiscoveredBlob(work.externalObjectId(), key, locator.toString(), filename,
                    NotionBlobLedger.guessMediaType(filename), null, null, work.sourceVersion()));
        }
        support.blobs().register(work.jobId(), blobs);
        return MigrationStageOutcome.ok();
    }

    private void write(MigrationStageWork work, boolean complete, NotionCrawlState state, JsonNode snapshot) {
        ObjectNode payload = support.object();
        payload.put("kind", NotionStageSupport.API_PAGE);
        payload.put("complete", complete);
        payload.set("crawl", support.objectMapper().valueToTree(state));
        payload.set("snapshot", snapshot);
        support.writeJson(work, MigrationPayloadKind.SNAPSHOT, payload);
    }

    private MigrationStageOutcome database(MigrationStageWork work, NotionApiClient client, String databaseId) {
        NotionDataSourceReader reader = new NotionDataSourceReader(client);
        JsonNode database = client.retrieveDatabase(databaseId);
        List<MigrationStageIssue> issues = new ArrayList<>();
        ObjectNode payload = support.object();
        payload.put("kind", NotionStageSupport.API_DATABASE);
        payload.put("complete", true);
        payload.set("database", database);
        ArrayNode sources = payload.putArray("sources");
        for (JsonNode ref : database.path("data_sources")) {
            String sourceId = NotionApiClient.id(ref.path("id").asText(""));
            ObjectNode source = sources.addObject();
            source.put("id", sourceId);
            source.put("name", ref.path("name").asText(""));
            source.set("schema", reader.schema(sourceId));
            ArrayNode rows = source.putArray("rows");
            boolean truncated = false;
            boolean capped = false;
            long bytes = 0;
            String cursor = null;
            do {
                NotionDataSourceReader.RowPage page = reader.rows(sourceId, cursor);
                for (JsonNode row : page.rows()) {
                    // 표가 쓰는 것(id·properties)만 남긴다 — 아이콘·표지·작성자·부모 등은 행 문서 쪽에서 옮긴다
                    ObjectNode slim = support.object();
                    slim.set("id", row.path("id"));
                    slim.set("properties", row.path("properties"));
                    long size = slim.toString().length();
                    if (rows.size() >= tableRows || bytes + size > tableBytes) {
                        capped = true;
                        break;
                    }
                    rows.add(slim);
                    bytes += size;
                }
                truncated |= page.truncated();
                cursor = capped ? null : page.nextCursor();
            } while (cursor != null);
            source.put("truncated", truncated);
            source.put("capped", capped);
            if (truncated) {
                issues.add(MigrationStageIssue.warning(NotionIssues.DATA_SOURCE_TRUNCATED, "data_source:" + sourceId));
            }
            if (capped) {
                issues.add(MigrationStageIssue.warning(NotionIssues.DATABASE_TABLE_CAPPED, "data_source:" + sourceId));
            }
        }
        support.writeJson(work, MigrationPayloadKind.SNAPSHOT, payload);
        return MigrationStageOutcome.ok(issues);
    }
}
