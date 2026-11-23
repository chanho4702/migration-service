package com.platform.migrationservice.migration.notion.engine;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.discovery.DiscoveredBlob;
import com.platform.migrationservice.migration.model.MigrationPayloadKind;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationStage;
import com.platform.migrationservice.migration.notion.NotionNormalizationException;
import com.platform.migrationservice.migration.notion.export.NotionExportException;
import com.platform.migrationservice.migration.notion.export.NotionExportPaths;
import com.platform.migrationservice.migration.notion.export.ZipEntryLocator;
import com.platform.migrationservice.migration.notion.export.html.NotionHtmlAssetRef;
import com.platform.migrationservice.migration.notion.export.html.NotionHtmlPage;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.migration.worker.MigrationStageHandler;
import com.platform.migrationservice.migration.worker.MigrationStageIssue;
import com.platform.migrationservice.migration.worker.MigrationStageOutcome;
import com.platform.migrationservice.migration.worker.MigrationStageWork;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 노션 내보내기 EXTRACT — 페이지 HTML을 좌표로 읽어 스냅샷에 담고, 그 페이지가 참조하는 아카이브 안 파일을
 * blob 원장에 올린다(바이트는 아직 안 보낸다 — W2).
 *
 * <p>원본 API가 없어 속도 제한도 없다. 실패는 아카이브 거부(비재시도)·IO(재시도) 둘뿐이다.
 * 같은 파일을 여러 페이지가 참조하면 페이지마다 따로 올린다(blob 키에 페이지 id를 넣는다) — 위키 첨부가
 * 페이지에 매달리기 때문이다.</p>
 */
@Component
@ConditionalOnProperty(name = "platform.migration.notion.handlers-enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
public class NotionExportExtractHandler implements MigrationStageHandler {

    private final NotionStageSupport support;

    @Override
    public MigrationProvider provider() {
        return MigrationProvider.NOTION_EXPORT;
    }

    @Override
    public MigrationStage stage() {
        return MigrationStage.EXTRACT;
    }

    @Override
    public MigrationStageOutcome handle(MigrationStageWork work) {
        try (NotionExportSessions.Lease lease = support.sessions().lease(work.jobId(), support.source(work))) {
            return handle(work, lease.session());
        }
    }

    private MigrationStageOutcome handle(MigrationStageWork work, NotionExportSessions.Session session) {
        ZipEntryLocator locator;
        try {
            locator = ZipEntryLocator.parse(work.payloadRef());
        } catch (IllegalArgumentException exception) {
            throw new MigrationStageException(NotionIssues.SOURCE_INVALID, false, exception);
        }
        if (locator.size() > session.archive().limits().maxHtmlBytes()) {
            throw MigrationStageException.permanent("NOTION_EXPORT_HTML_TOO_LARGE");
        }
        String path;
        byte[] html;
        try {
            path = NotionExportPaths.normalizeEntryName(session.archive().entryName(locator));
            try (InputStream input = session.archive().open(locator)) {
                html = input.readAllBytes();
            }
        } catch (NotionExportException exception) {
            throw NotionIssues.fromExport(exception);
        } catch (IOException | UncheckedIOException exception) {
            if (exception.getCause() instanceof NotionExportException export) {
                throw NotionIssues.fromExport(export);
            }
            throw new MigrationStageException(NotionIssues.EXPORT_IO, true, exception);
        }

        String text = new String(html, StandardCharsets.UTF_8);
        ObjectNode snapshot = support.object();
        snapshot.put("kind", NotionStageSupport.EXPORT_PAGE);
        snapshot.put("path", path);
        snapshot.put("html", text);
        support.writeJson(work, MigrationPayloadKind.SNAPSHOT, snapshot);

        List<MigrationStageIssue> issues = new ArrayList<>();
        List<DiscoveredBlob> blobs = new ArrayList<>();
        java.util.Set<String> names = new java.util.HashSet<>();
        NotionHtmlPage page;
        try {
            page = NotionHtmlPage.parse(new ByteArrayInputStream(html), path, Long.MAX_VALUE);
        } catch (IOException | NotionNormalizationException exception) {
            throw new MigrationStageException(NotionIssues.SNAPSHOT_INVALID, false, exception);
        }
        for (NotionHtmlAssetRef asset : page.assetReferences()) {
            Optional<ZipEntryLocator> entry = session.index().asset(asset.path());
            if (entry.isEmpty()) {
                // 노션이 내보내기에서 뺀 파일(권한·외부 저장소)이거나 다른 파트가 빠졌다.
                issues.add(MigrationStageIssue.warning(NotionIssues.EXPORT_ASSET_MISSING, "/" + asset.path()));
                continue;
            }
            String key = "notion-export:" + work.externalObjectId() + ":" + asset.path();
            ObjectNode locatorJson = support.object();
            locatorJson.put("kind", NotionBlobSourceOpeners.EXPORT_ENTRY);
            locatorJson.put("key", key);
            locatorJson.put("path", asset.path());
            locatorJson.put("locator", entry.get().toLocatorString());
            String filename = NotionBlobLedger.uniqueName(names, NotionExportPaths.fileName(asset.path()),
                    NotionExportDiscoverySource.sha256(asset.path()).substring(0, 8));
            blobs.add(new DiscoveredBlob(work.externalObjectId(), key, locatorJson.toString(), filename,
                    NotionBlobLedger.guessMediaType(filename), entry.get().size(), null,
                    "export:" + Long.toHexString(entry.get().crc32())));
        }
        support.blobs().register(work.jobId(), blobs);
        return MigrationStageOutcome.ok(issues);
    }
}
