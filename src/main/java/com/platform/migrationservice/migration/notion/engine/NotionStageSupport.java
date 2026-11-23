package com.platform.migrationservice.migration.notion.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.MigrationPayloadStore;
import com.platform.migrationservice.migration.ir.DocumentIrValidationException;
import com.platform.migrationservice.migration.model.MigrationPayloadKind;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.normalization.MigrationNormalizationIssue;
import com.platform.migrationservice.migration.normalization.ResolvedMigrationAsset;
import com.platform.migrationservice.migration.notion.NotionDatabaseNormalizer;
import com.platform.migrationservice.migration.notion.NotionNormalizationException;
import com.platform.migrationservice.migration.notion.NotionNormalizationRequest;
import com.platform.migrationservice.migration.notion.NotionNormalizationResult;
import com.platform.migrationservice.migration.notion.NotionPageSnapshotNormalizer;
import com.platform.migrationservice.migration.notion.api.NotionFileLocator;
import com.platform.migrationservice.migration.notion.export.NotionExportIds;
import com.platform.migrationservice.migration.notion.export.NotionExportIndex;
import com.platform.migrationservice.migration.notion.export.NotionExportPageRef;
import com.platform.migrationservice.migration.notion.export.NotionExportPaths;
import com.platform.migrationservice.migration.notion.export.ZipEntryLocator;
import com.platform.migrationservice.migration.notion.export.html.NotionExportLinkResolver;
import com.platform.migrationservice.migration.notion.export.html.NotionHtmlNormalizationRequest;
import com.platform.migrationservice.migration.notion.export.html.NotionHtmlPage;
import com.platform.migrationservice.migration.notion.export.html.NotionHtmlPageNormalizer;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.migration.worker.MigrationStageIssue;
import com.platform.migrationservice.migration.worker.MigrationStageWork;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 노션 공급자 handler들이 함께 쓰는 일 — 스냅샷 읽기, 공급자별 정규화(내보내기 HTML · API 페이지 · API DB),
 * 전송된 첨부를 IR 자산으로 바꾸기.
 *
 * <h2>스냅샷 페이로드 모양(EXTRACT가 쓴다)</h2>
 * <ul>
 *   <li>{@code {"kind":"notion-export-page","path":…,"html":…}}</li>
 *   <li>{@code {"kind":"notion-api-page","complete":bool,"crawl":<NotionCrawlState>,"snapshot":<정규화기 입력>}}</li>
 *   <li>{@code {"kind":"notion-api-database","complete":true,"database":…,"sources":[…]}}</li>
 * </ul>
 * 첨부 blob 행의 {@code locatorJson}은 {@code {"key":<blobKey>,"path"?:<아카이브 경로>,"locator":<좌표>}}다 —
 * 원장의 {@code source_key}는 키의 해시라, 키 자체(경로·블록 id 대조용)를 여기 둔다.
 */
@Component
@RequiredArgsConstructor
public class NotionStageSupport {

    public static final String EXPORT_PAGE = "notion-export-page";
    public static final String API_PAGE = "notion-api-page";
    public static final String API_DATABASE = "notion-api-database";

    private final MigrationPayloadStore payloads;
    private final MigrationSourceRepository sources;
    private final NotionBlobLedger blobs;
    private final NotionExportSessions sessions;
    private final NotionHtmlPageNormalizer htmlNormalizer;
    private final NotionPageSnapshotNormalizer pageNormalizer;
    private final NotionDatabaseNormalizer databaseNormalizer;
    private final ObjectMapper objectMapper;

    public MigrationPayloadStore payloads() {
        return payloads;
    }

    public NotionBlobLedger blobs() {
        return blobs;
    }

    public NotionExportSessions sessions() {
        return sessions;
    }

    public ObjectMapper objectMapper() {
        return objectMapper;
    }

    public MigrationSource source(MigrationStageWork work) {
        return sources.findById(work.jobId())
                .orElseThrow(() -> MigrationStageException.permanent(NotionIssues.SOURCE_MISSING));
    }

    public JsonNode readJson(String body, String code) {
        try {
            return objectMapper.readTree(body);
        } catch (JsonProcessingException exception) {
            throw MigrationStageException.permanent(code);
        }
    }

    public void writeJson(MigrationStageWork work, MigrationPayloadKind kind, JsonNode body) {
        payloads.write(work.jobId(), work.itemId(), kind, body.toString());
    }

    public ObjectNode object() {
        return objectMapper.createObjectNode();
    }

    /**
     * 스냅샷 → IR(+ 정규화 손실). 전송이 끝난 첨부만 자산으로 싣는다 — 나머지는 정규화기가 "옮기지 못한 요소"로
     * 본문에 남기고 ERROR 이슈를 단다(조용히 지우지 않는다).
     */
    public NormalizeResult normalize(MigrationStageWork work) {
        MigrationPayloadStore.StoredPayload stored = payloads.require(work.itemId(), MigrationPayloadKind.SNAPSHOT);
        JsonNode snapshot = readJson(stored.body(), NotionIssues.SNAPSHOT_INVALID);
        List<com.platform.migrationservice.migration.blob.BlobLedger.BlobRow> rows = blobs.forItem(work.jobId(), work.itemId());
        NotionNormalizationResult result;
        try {
            result = switch (snapshot.path("kind").asText("")) {
                case EXPORT_PAGE -> normalizeExport(work, stored, snapshot, rows);
                case API_PAGE -> {
                    if (!snapshot.path("complete").asBoolean(false)) {
                        throw MigrationStageException.permanent(NotionIssues.SNAPSHOT_INVALID);
                    }
                    yield pageNormalizer.normalize(new NotionNormalizationRequest(snapshot.path("snapshot"),
                            work.sourceInstanceId(), stored.createdAt(), work.sourceChecksum(), work.payloadRef(),
                            assetsByBlock(rows)));
                }
                case API_DATABASE -> databaseNormalizer.normalize(snapshot, work.sourceInstanceId(),
                        stored.createdAt(), work.sourceChecksum(), work.payloadRef());
                default -> throw MigrationStageException.permanent(NotionIssues.SNAPSHOT_INVALID);
            };
        } catch (DocumentIrValidationException exception) {
            throw new MigrationStageException(NotionIssues.IR_INVALID, false, exception);
        } catch (NotionNormalizationException exception) {
            throw new MigrationStageException(NotionIssues.SNAPSHOT_INVALID, false, exception);
        }
        payloads.write(work.jobId(), work.itemId(), MigrationPayloadKind.IR, result.documentIr().toString());
        List<MigrationStageIssue> issues = result.issues().stream().map(NotionStageSupport::toStageIssue).toList();
        return new NormalizeResult(result.documentIr(), issues);
    }

    public record NormalizeResult(JsonNode documentIr, List<MigrationStageIssue> issues) {
    }

    private NotionNormalizationResult normalizeExport(MigrationStageWork work,
                                                      MigrationPayloadStore.StoredPayload stored,
                                                      JsonNode snapshot, List<com.platform.migrationservice.migration.blob.BlobLedger.BlobRow> rows) {
        String path = snapshot.path("path").asText("");
        String html = snapshot.path("html").asText("");
        NotionHtmlPage page;
        try {
            page = NotionHtmlPage.parse(new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8)), path,
                    Long.MAX_VALUE);
        } catch (IOException exception) {
            throw new MigrationStageException(NotionIssues.SNAPSHOT_INVALID, false, exception);
        }
        ZipEntryLocator locator = ZipEntryLocator.parse(work.payloadRef());
        NotionExportPageRef ref = new NotionExportPageRef(path, work.externalObjectId(),
                NotionExportIds.fromName(NotionExportPaths.fileName(path)).isEmpty(),
                NotionExportIds.titleFromName(NotionExportPaths.fileName(path)), null, 0, locator);
        return htmlNormalizer.normalize(page, new NotionHtmlNormalizationRequest(work.sourceInstanceId(), ref,
                stored.createdAt(), work.sourceChecksum(), work.payloadRef(), linkResolver(work), assetsByPath(rows)));
    }

    /**
     * 상대 링크 → 페이지 id. 이 노드의 내보내기 세션 색인을 쓴다(없으면 만든다). 세션을 못 열면 파일명 id 후보로
     * 대신한다 — 링크 하나 때문에 문서를 데드레터로 보내지 않는다.
     */
    private NotionExportLinkResolver linkResolver(MigrationStageWork work) {
        NotionExportLinkResolver byName = path -> NotionExportIds.fromName(NotionExportPaths.fileName(path));
        try {
            NotionExportIndex index;
            // 색인은 원장(JDBC) 리더라 세션을 반납한 뒤에도 쓸 수 있다 — 아카이브 핸들만 세션에 매여 있다
            try (NotionExportSessions.Lease lease = sessions.lease(work.jobId(), source(work))) {
                index = lease.session().index();
            }
            NotionExportLinkResolver byIndex = NotionExportLinkResolver.of(index);
            return path -> byIndex.pageIdForPath(path).or(() -> byName.pageIdForPath(path));
        } catch (MigrationStageException exception) {
            return byName;
        }
    }

    private Map<String, ResolvedMigrationAsset> assetsByPath(List<com.platform.migrationservice.migration.blob.BlobLedger.BlobRow> rows) {
        Map<String, ResolvedMigrationAsset> assets = new HashMap<>();
        for (com.platform.migrationservice.migration.blob.BlobLedger.BlobRow row : rows) {
            if (!NotionBlobLedger.resolvable(row)) {
                continue;
            }
            JsonNode locator = readJson(row.locatorJson(), NotionIssues.SNAPSHOT_INVALID);
            String path = locator.path("path").asText("");
            if (!path.isBlank()) {
                assets.put(path, NotionBlobLedger.asset(locator.path("key").asText(path), row));
            }
        }
        return assets;
    }

    private Map<String, ResolvedMigrationAsset> assetsByBlock(List<com.platform.migrationservice.migration.blob.BlobLedger.BlobRow> rows) {
        Map<String, ResolvedMigrationAsset> assets = new HashMap<>();
        for (com.platform.migrationservice.migration.blob.BlobLedger.BlobRow row : rows) {
            if (!NotionBlobLedger.resolvable(row)) {
                continue;
            }
            JsonNode locator = readJson(row.locatorJson(), NotionIssues.SNAPSHOT_INVALID);
            String key = locator.path("key").asText("");
            Optional<NotionFileLocator> file = parseFileLocator(locator.path("locator").asText(""));
            file.filter(NotionFileLocator::isBlock)
                    .ifPresent(found -> assets.put(found.blockId(), NotionBlobLedger.asset(key, row)));
        }
        return assets;
    }

    private static Optional<NotionFileLocator> parseFileLocator(String value) {
        try {
            return Optional.of(NotionFileLocator.parse(value));
        } catch (IllegalArgumentException exception) {
            return Optional.empty();
        }
    }

    static MigrationStageIssue toStageIssue(MigrationNormalizationIssue issue) {
        return new MigrationStageIssue(issue.severity(), issue.code(), issue.sourcePath());
    }
}
