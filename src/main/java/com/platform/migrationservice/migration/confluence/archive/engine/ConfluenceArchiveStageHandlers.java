package com.platform.migrationservice.migration.confluence.archive.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.migration.MigrationIssueReset;
import com.platform.migrationservice.migration.MigrationPayloadStore;
import com.platform.migrationservice.migration.blob.BlobLedger;
import com.platform.migrationservice.migration.blob.BlobTransferPort;
import com.platform.migrationservice.migration.blob.BlobTransferService;
import com.platform.migrationservice.migration.confluence.ConfluenceMediaReference;
import com.platform.migrationservice.migration.confluence.ConfluenceNormalizationException;
import com.platform.migrationservice.migration.confluence.ConfluenceNormalizationRequest;
import com.platform.migrationservice.migration.confluence.ConfluenceNormalizationResult;
import com.platform.migrationservice.migration.confluence.ConfluenceStorageNormalizer;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchiveAttachmentRef;
import com.platform.migrationservice.migration.confluence.handler.ConfluenceDcIssues;
import com.platform.migrationservice.migration.confluence.handler.ConfluenceDcResolveHandler;
import com.platform.migrationservice.migration.confluence.handler.ConfluenceDcVerifyHandler;
import com.platform.migrationservice.migration.confluence.media.MigrationMediaManifest;
import com.platform.migrationservice.migration.ir.DocumentIrValidationException;
import com.platform.migrationservice.migration.model.MigrationObjectMapping;
import com.platform.migrationservice.migration.model.MigrationPayloadKind;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationStage;
import com.platform.migrationservice.migration.normalization.DocumentIrAssetRole;
import com.platform.migrationservice.migration.normalization.ResolvedMigrationAsset;
import com.platform.migrationservice.migration.repository.MigrationObjectMappingRepository;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.migration.worker.MigrationStageHandler;
import com.platform.migrationservice.migration.worker.MigrationStageIssue;
import com.platform.migrationservice.migration.worker.MigrationStageOutcome;
import com.platform.migrationservice.migration.worker.MigrationStageWork;
import com.platform.migrationservice.wiki.WikiImportApi;
import com.platform.migrationservice.wiki.WikiPageExistence;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 아카이브 공급자의 NORMALIZE·MEDIA_COPY·RESOLVE·VERIFY.
 *
 * <ul>
 *   <li>NORMALIZE: DC와 같은 정규화기 + blob 원장에서 이미 위키에 확정된 첨부를 해결된 자산으로(재실행·델타)</li>
 *   <li>MEDIA_COPY: EXTRACT가 등록한 blob을 통합 포트로 {@code stage}(지문·필요하면 스풀, X-8b) → MEDIA_MANIFEST(blob id)
 *       → 자산과 함께 재정규화. DC MEDIA_COPY와 같은 산출물이라 RESOLVE의 첨부 업로드가 그대로 받는다</li>
 *   <li>RESOLVE·VERIFY: DC handler에 <b>공급자를 CONFLUENCE_DC로 바꿔</b> 위임한다(object map 이름공간 공유 — 아카이브 1차
 *       → DC REST 델타). RESOLVE는 문서의 원본 스페이스를 매핑된 대상 스페이스로 바꿔 넘긴다</li>
 * </ul>
 */
@Configuration
@Slf4j
public class ConfluenceArchiveStageHandlers {

    /** object map 이름공간 — DC REST 경로와 공유한다. */
    public static MigrationStageWork asDcNamespace(MigrationStageWork w) {
        return new MigrationStageWork(w.jobId(), w.itemId(), w.claimToken(), MigrationProvider.CONFLUENCE_DC,
                w.sourceInstanceId(), w.mode(), w.targetSpaceId(), w.requestedBy(), w.stage(), w.externalObjectId(),
                w.sourceVersion(), w.sourceChecksum(), w.payloadRef(), w.targetPageId(), w.siblingOrder(), w.attempt(),
                w.deferredSince(), w.claimedAt());
    }

    /** 새로 만들기 매핑 — 위키 `POST /spaces`(키 멱등, E-2.8). 잡 시작이 이미 풀어 두면 여기 오지 않는다. */
    @Bean
    @ConditionalOnMissingBean(ArchiveSpaceProvisioner.class)
    ArchiveSpaceProvisioner archiveSpaceProvisioner(WikiImportApi wiki) {
        return (actorId, key, name) -> wiki.createSpace(actorId, key, name).spaceId();
    }

    @Bean
    MigrationStageHandler confluenceArchiveNormalizeHandler(ConfluenceStorageNormalizer normalizer,
                                                            MigrationPayloadStore payloads,
                                                            ConfluenceArchiveBlobLedger blobs,
                                                            ObjectMapper objectMapper) {
        return new Handler(MigrationStage.NORMALIZE) {
            @Override
            public MigrationStageOutcome handle(MigrationStageWork work) {
                Map<String, ResolvedMigrationAsset> assets = new LinkedHashMap<>();
                for (BlobLedger.BlobRow row : blobs.forItem(work.jobId(), work.itemId())) {
                    if (row.completed() && row.actualSha256() != null && ConfluenceArchiveBlobLedger.isCurrent(row)) {
                        ResolvedMigrationAsset asset = ConfluenceArchiveBlobLedger.asset(row);
                        assets.put(asset.sourceExternalId(), asset);
                    }
                }
                return normalize(work, normalizer, payloads, objectMapper, assets, null);
            }
        };
    }

    @Bean
    MigrationStageHandler confluenceArchiveMediaCopyHandler(ConfluenceStorageNormalizer normalizer,
                                                            MigrationPayloadStore payloads,
                                                            ConfluenceArchiveBlobLedger blobs,
                                                            BlobTransferPort port, BlobLedger ledger,
                                                            MigrationObjectMappingRepository mappings,
                                                            WikiPageExistence existence,
                                                            MigrationIssueReset issueReset,
                                                            ObjectMapper objectMapper) {
        return new Handler(MigrationStage.MEDIA_COPY) {
            @Override
            public MigrationStageOutcome handle(MigrationStageWork work) {
                List<BlobLedger.BlobRow> rows = blobs.forItem(work.jobId(), work.itemId()).stream()
                        .filter(ConfluenceArchiveBlobLedger::isCurrent)
                        .toList();
                if (rows.isEmpty() || work.dryRun()) {
                    return MigrationStageOutcome.ok();
                }
                if (alreadyImported(work, mappings, existence) && !ledger.hasOpen(work.jobId(), work.itemId())) {
                    // 같은 상태로 이미 옮겨진 문서이고 열린 첨부도 없다 — RESOLVE도 손대지 않는다(DC와 같은 판정).
                    // 열린 첨부가 있으면(첨부 재시도 POST /blobs/retry) 문서는 그대로 두고 그 첨부만 stage한다 —
                    // RESOLVE(DC 위임)의 unchanged 분기가 port.upload + 본문 참조 갱신만 한다(새 리비전 없음).
                    return MigrationStageOutcome.ok();
                }
                List<MigrationStageIssue> issues = new ArrayList<>();
                List<MigrationMediaManifest.Entry> entries = new ArrayList<>();
                for (BlobLedger.BlobRow row : rows) {
                    ArchiveAttachmentRef ref = ConfluenceArchiveBlobLedger.refOf(row.locatorJson());
                    String type = row.mediaType() != null && !row.mediaType().isBlank()
                            ? row.mediaType() : "application/octet-stream";
                    if (row.completed()) {
                        entries.add(new MigrationMediaManifest.Entry(row.filename(), type, row.transferredBytes(),
                                row.actualSha256(), ref.version(), row.id()));
                        continue;
                    }
                    BlobTransferService.Staged staged;
                    try {
                        staged = port.stage(work.jobId(), row.id());
                    } catch (MigrationStageException exception) {
                        if (exception.isRetryable()) {
                            throw exception; // 원본을 잠시 못 읽는다 — 삼키면 첨부 빠진 문서가 성공으로 남는다
                        }
                        // 엔트리 없음·0바이트·폭탄·상한 초과 — 그 첨부만 데드레터, 문서는 옮긴다
                        ledger.deadLetter(work.jobId(), row.id(), exception.getCode(), Instant.now());
                        issues.add(MigrationStageIssue.warning(exception.getCode(), "attachment:" + row.filename()));
                        continue;
                    }
                    String contentType = staged.contentType() != null ? staged.contentType() : type;
                    entries.add(new MigrationMediaManifest.Entry(row.filename(), contentType, staged.size(),
                            staged.sha256(), ref.version(), row.id()));
                }
                try {
                    payloads.write(work.itemId(), MigrationPayloadKind.MEDIA_MANIFEST,
                            objectMapper.writeValueAsString(MigrationMediaManifest.of(entries)));
                } catch (JsonProcessingException e) {
                    throw new IllegalStateException("첨부 목록을 기록하지 못했습니다", e);
                }
                if (!entries.isEmpty()) {
                    Map<String, ResolvedMigrationAsset> assets = new LinkedHashMap<>();
                    for (MigrationMediaManifest.Entry entry : entries) {
                        String reference = ConfluenceMediaReference.attachment(entry.filename());
                        assets.put(reference, new ResolvedMigrationAsset(
                                ConfluenceArchiveBlobLedger.mediaId(entry.filename()), reference, entry.filename(),
                                entry.contentType(), entry.size(), entry.checksum(),
                                entry.contentType().startsWith("image/")
                                        ? DocumentIrAssetRole.INLINE : DocumentIrAssetRole.ATTACHMENT));
                    }
                    issues.addAll(normalize(work, normalizer, payloads, objectMapper, assets, issueReset).issues());
                }
                return MigrationStageOutcome.ok(issues);
            }
        };
    }

    private static boolean alreadyImported(MigrationStageWork work, MigrationObjectMappingRepository mappings,
                                           WikiPageExistence existence) {
        return mappings.findBySourceKey(MigrationObjectMapping.sourceKeyFor(MigrationProvider.CONFLUENCE_DC,
                        work.sourceInstanceId(), work.externalObjectId()))
                .filter(mapping -> work.sourceChecksum().equals(mapping.getSourceChecksum()))
                .map(MigrationObjectMapping::getTargetPageId)
                .filter(java.util.Objects::nonNull)
                .map(pageId -> existence.exists(work.requestedBy(), pageId))
                .orElse(false);
    }

    @Bean
    MigrationStageHandler confluenceArchiveResolveHandler(ConfluenceDcResolveHandler dc, ArchiveSpaceTargets spaces,
                                                          MigrationPayloadStore payloads, ObjectMapper objectMapper) {
        return new Handler(MigrationStage.RESOLVE) {
            @Override
            public MigrationStageOutcome handle(MigrationStageWork work) {
                // 사이트 내보내기: 문서의 원본 스페이스 → 매핑된 대상 스페이스로 나눠 넣는다(매핑이 없으면 잡 대상).
                String spaceKey = sourceSpaceKey(work, payloads, objectMapper);
                long target = spaces.targetFor(work, spaceKey);
                return dc.handle(asDcNamespace(ArchiveSpaceTargets.withTargetSpace(work, target)));
            }
        };
    }

    private static String sourceSpaceKey(MigrationStageWork work, MigrationPayloadStore payloads,
                                         ObjectMapper objectMapper) {
        try {
            return objectMapper.readTree(payloads.require(work.itemId(), MigrationPayloadKind.SNAPSHOT).body())
                    .path("content").path("space").path("key").asText("");
        } catch (JsonProcessingException e) {
            throw MigrationStageException.permanent(ConfluenceDcIssues.SNAPSHOT_INVALID);
        }
    }

    @Bean
    MigrationStageHandler confluenceArchiveVerifyHandler(ConfluenceDcVerifyHandler dc) {
        return new Handler(MigrationStage.VERIFY) {
            @Override
            public MigrationStageOutcome handle(MigrationStageWork work) {
                return dc.handle(asDcNamespace(work));
            }
        };
    }

    /**
     * 스냅샷 → IR. issueReset이 있으면(MEDIA_COPY 재정규화) 첫 패스의 정규화 손실 기록을 지운다 — 자산이 생겨
     * 틀린 말이 된다. 재정규화 실패는 첫 패스 IR을 유지하고 경고만 남긴다(본문을 잃지 않게).
     */
    static MigrationStageOutcome normalize(MigrationStageWork work, ConfluenceStorageNormalizer normalizer,
                                           MigrationPayloadStore payloads, ObjectMapper objectMapper,
                                           Map<String, ResolvedMigrationAsset> assets, MigrationIssueReset issueReset) {
        MigrationPayloadStore.StoredPayload stored = payloads.require(work.itemId(), MigrationPayloadKind.SNAPSHOT);
        JsonNode snapshot;
        try {
            snapshot = objectMapper.readTree(stored.body());
        } catch (JsonProcessingException e) {
            throw MigrationStageException.permanent(ConfluenceDcIssues.SNAPSHOT_INVALID);
        }
        ConfluenceNormalizationResult result;
        try {
            result = normalizer.normalize(new ConfluenceNormalizationRequest(snapshot, work.sourceInstanceId(),
                    stored.createdAt(), work.sourceChecksum(), work.payloadRef(), assets));
        } catch (DocumentIrValidationException | ConfluenceNormalizationException e) {
            if (issueReset != null) {
                log.warn("첨부 반영 후 재정규화 실패 — 첫 패스 IR을 유지한다: item={}", work.itemId(), e);
                return MigrationStageOutcome.ok(List.of(MigrationStageIssue.warning(
                        ConfluenceDcIssues.ATTACHMENT_REF_UNRESOLVED, "page:" + work.externalObjectId())));
            }
            throw new MigrationStageException(e instanceof DocumentIrValidationException
                    ? ConfluenceDcIssues.IR_INVALID : ConfluenceDcIssues.SNAPSHOT_INVALID, false, e);
        }
        payloads.write(work.itemId(), MigrationPayloadKind.IR, result.documentIr().toString());
        if (issueReset != null) {
            issueReset.clearNormalizationIssues(work.itemId());
        }
        return MigrationStageOutcome.ok(result.issues().stream()
                .map(issue -> new MigrationStageIssue(issue.severity(), issue.code(), issue.sourcePath()))
                .toList());
    }

    private abstract static class Handler implements MigrationStageHandler {
        private final MigrationStage stage;

        Handler(MigrationStage stage) {
            this.stage = stage;
        }

        @Override
        public MigrationProvider provider() {
            return MigrationProvider.CONFLUENCE_ARCHIVE;
        }

        @Override
        public MigrationStage stage() {
            return stage;
        }
    }
}
