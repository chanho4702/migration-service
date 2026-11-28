package com.platform.migrationservice.migration.confluence.archive.engine;

import com.platform.migrationservice.migration.MigrationPayloadStore;
import com.platform.migrationservice.migration.confluence.ConfluenceFragmentConverter;
import com.platform.migrationservice.migration.confluence.archive.ArchiveException;
import com.platform.migrationservice.migration.confluence.archive.ArchiveIssue;
import com.platform.migrationservice.migration.confluence.archive.ConfluenceArchiveReader;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchiveAttachmentRef;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchivePageBundle;
import com.platform.migrationservice.migration.confluence.comment.MigrationCommentExtractor;
import com.platform.migrationservice.migration.confluence.handler.ConfluenceDcIssues;
import com.platform.migrationservice.migration.confluence.history.MigrationHistoryExtractor;
import com.platform.migrationservice.migration.discovery.DiscoveredBlob;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobOptions;
import com.platform.migrationservice.migration.model.MigrationPayloadKind;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.model.MigrationStage;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.migration.worker.MigrationStageHandler;
import com.platform.migrationservice.migration.worker.MigrationStageIssue;
import com.platform.migrationservice.migration.worker.MigrationStageOutcome;
import com.platform.migrationservice.migration.worker.MigrationStageWork;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 아카이브 EXTRACT — 색인에서 문서 하나를 조립해 DC EXTRACT와 같은 산출물을 남긴다. 원본 요청은 0이다.
 *
 * <ul>
 *   <li>SNAPSHOT: 스냅샷 v1(DC와 같은 모양) — NORMALIZE·RESOLVE가 그대로 받는다</li>
 *   <li>COMMENTS·HISTORY: 조립기가 DC REST 모양으로 낸 목록을 DC 추출기의 변환부({@code extractFrom})에 넘긴다 —
 *       인라인 강등·답글 평탄화·이력 크기 상한이 DC와 같다</li>
 *   <li>첨부: blob 원장에 현재본 위치를 등록한다 — 바이트는 MEDIA_COPY(통합 포트 stage)·RESOLVE(upload)가 옮긴다</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class ConfluenceArchiveExtractHandler implements MigrationStageHandler {

    private final ConfluenceArchiveSessions sessions;
    private final MigrationSourceRepository sources;
    private final MigrationJobRepository jobs;
    private final MigrationPayloadStore payloads;
    private final MigrationCommentExtractor comments;
    private final MigrationHistoryExtractor history;
    private final ConfluenceArchiveBlobLedger blobs;

    @Override
    public MigrationProvider provider() {
        return MigrationProvider.CONFLUENCE_ARCHIVE;
    }

    @Override
    public MigrationStage stage() {
        return MigrationStage.EXTRACT;
    }

    @Override
    public MigrationStageOutcome handle(MigrationStageWork work) {
        MigrationSource source = sources.findById(work.jobId())
                .orElseThrow(() -> MigrationStageException.permanent(ConfluenceDcIssues.SOURCE_MISSING));
        MigrationJobOptions options = jobs.findById(work.jobId())
                .map(MigrationJob::getOptionsJson)
                .map(MigrationJobOptions::parse)
                .orElseGet(MigrationJobOptions::defaults);
        ArchivePageBundle bundle;
        try (ConfluenceArchiveSessions.Lease lease = sessions.lease(work.jobId(), source)) {
            // 첨부는 현재본만 — 위키 import에 첨부 이전 버전을 쌓는 계약이 없다(ALL이면 알리기만 한다).
            bundle = lease.reader().assemble(work.externalObjectId(), Math.max(0, options.historyVersions()), false);
        } catch (ArchiveException e) {
            throw e.toStageException();
        }
        payloads.write(work.itemId(), MigrationPayloadKind.SNAPSHOT, bundle.snapshot().toString());

        List<MigrationStageIssue> issues = new ArrayList<>();
        if ("ALL".equalsIgnoreCase(options.attachmentVersions()) && !bundle.attachments().isEmpty()) {
            issues.add(MigrationStageIssue.info(ConfluenceArchiveIssues.ATTACHMENT_HISTORY_UNSUPPORTED,
                    "page:" + work.externalObjectId()));
        }
        for (ArchiveIssue issue : bundle.issues()) {
            issues.add(issue.toStageIssue());
        }
        String observed = bundle.snapshot().path("content").path("version").path("number").asText("");
        if (work.sourceVersion() != null && !work.sourceVersion().isBlank() && !work.sourceVersion().equals(observed)) {
            // 발견 뒤 아카이브가 바뀌었다(다른 백업으로 갈아 끼움) — 지금 색인 기준으로 옮기고 알린다.
            issues.add(MigrationStageIssue.warning(ConfluenceDcIssues.SOURCE_VERSION_DRIFT,
                    "page:" + work.externalObjectId()));
        }

        ConfluenceFragmentConverter.Fragment fragment = new ConfluenceFragmentConverter.Fragment(
                work.sourceInstanceId(), Instant.now(), work.sourceChecksum(), work.payloadRef(),
                bundle.spaceKey(), null);
        issues.addAll(comments.extractFrom(work, bundle.comments(), fragment));
        issues.addAll(history.extractFrom(work, fragment, bundle.history()));

        if (work.dryRun()) {
            // dry-run은 원장 쓰기도 하지 않는다 — 무엇을 옮길지만 보고한다.
            for (ArchiveAttachmentRef ref : bundle.attachments()) {
                issues.add(MigrationStageIssue.info(ConfluenceDcIssues.ATTACHMENT_PLANNED, "attachment:" + ref.fileName()));
            }
            return MigrationStageOutcome.ok(issues);
        }
        List<DiscoveredBlob> rows = new ArrayList<>(bundle.attachments().size());
        for (ArchiveAttachmentRef ref : bundle.attachments()) {
            rows.add(ConfluenceArchiveBlobLedger.toBlob(work.externalObjectId(), ref));
        }
        int orphaned = blobs.register(work.jobId(), rows);
        if (orphaned > 0) {
            issues.add(MigrationStageIssue.error(ConfluenceArchiveIssues.BLOB_ORPHANED, "page:" + work.externalObjectId()));
        }
        return MigrationStageOutcome.ok(issues);
    }
}
