package com.platform.migrationservice.migration.confluence.archive.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.migration.MigrationIssueReset;
import com.platform.migrationservice.migration.MigrationPayloadStore;
import com.platform.migrationservice.migration.confluence.ConfluenceNormalizationException;
import com.platform.migrationservice.migration.confluence.ConfluenceNormalizationRequest;
import com.platform.migrationservice.migration.confluence.ConfluenceNormalizationResult;
import com.platform.migrationservice.migration.confluence.ConfluenceStorageNormalizer;
import com.platform.migrationservice.migration.confluence.handler.ConfluenceDcIssues;
import com.platform.migrationservice.migration.confluence.handler.ConfluenceDcResolveHandler;
import com.platform.migrationservice.migration.confluence.handler.ConfluenceDcVerifyHandler;
import com.platform.migrationservice.migration.ir.DocumentIrValidationException;
import com.platform.migrationservice.migration.model.MigrationPayloadKind;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationStage;
import com.platform.migrationservice.migration.normalization.ResolvedMigrationAsset;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.migration.worker.MigrationStageHandler;
import com.platform.migrationservice.migration.worker.MigrationStageIssue;
import com.platform.migrationservice.migration.worker.MigrationStageOutcome;
import com.platform.migrationservice.migration.worker.MigrationStageWork;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 아카이브 공급자의 NORMALIZE·MEDIA_COPY·RESOLVE·VERIFY.
 *
 * <ul>
 *   <li>NORMALIZE: DC와 같은 정규화기 + blob 원장에서 <b>전송된</b> 첨부만 해결된 자산으로</li>
 *   <li>MEDIA_COPY: 전송 포트({@link ConfluenceArchiveBlobTransferPort}, W2가 대체) 호출 뒤 새로 전송된 것이 있으면 재정규화</li>
 *   <li>RESOLVE·VERIFY: DC handler에 <b>공급자를 CONFLUENCE_DC로 바꿔</b> 위임한다. object map 키에 공급자가 들어가므로
 *       이렇게 해야 아카이브 1차와 DC REST 델타가 같은 이름공간(CONFLUENCE_DC, sourceInstanceId, content id)을 쓴다.
 *       부모 대기·링크 정리·제한·댓글·멱등 규칙도 DC와 한 벌이다.</li>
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

    @Bean
    @ConditionalOnMissingBean(ArchiveSpaceProvisioner.class)
    ArchiveSpaceProvisioner archiveSpaceProvisioner() {
        return new ArchiveSpaceProvisioner.Unsupported();
    }

    @Bean
    @ConditionalOnMissingBean(ConfluenceArchiveBlobTransferPort.class)
    ConfluenceArchiveBlobTransferPort confluenceArchiveBlobTransferPort() {
        return new ConfluenceArchiveBlobTransferPort.Pending();
    }

    @Bean
    MigrationStageHandler confluenceArchiveNormalizeHandler(ConfluenceStorageNormalizer normalizer,
                                                            MigrationPayloadStore payloads,
                                                            ConfluenceArchiveBlobLedger blobs,
                                                            ObjectMapper objectMapper) {
        return new Handler(MigrationStage.NORMALIZE) {
            @Override
            public MigrationStageOutcome handle(MigrationStageWork work) {
                return normalize(work, normalizer, payloads, blobs, objectMapper, null);
            }
        };
    }

    @Bean
    MigrationStageHandler confluenceArchiveMediaCopyHandler(ConfluenceStorageNormalizer normalizer,
                                                            MigrationPayloadStore payloads,
                                                            ConfluenceArchiveBlobLedger blobs,
                                                            ConfluenceArchiveBlobTransferPort transfer,
                                                            MigrationIssueReset issueReset,
                                                            ObjectMapper objectMapper) {
        return new Handler(MigrationStage.MEDIA_COPY) {
            @Override
            public MigrationStageOutcome handle(MigrationStageWork work) {
                List<ConfluenceArchiveBlobLedger.BlobRow> rows = blobs.forItem(work.jobId(), work.itemId());
                if (rows.isEmpty() || work.dryRun()) {
                    return MigrationStageOutcome.ok();
                }
                List<MigrationStageIssue> issues = new ArrayList<>(transfer.transfer(work, rows));
                // 전송된 것이 하나라도 있으면 다시 정규화한다 — NORMALIZE 뒤에 다른 풀이 전송을 끝냈을 수도 있다.
                boolean anyTransferred = blobs.forItem(work.jobId(), work.itemId()).stream()
                        .anyMatch(ConfluenceArchiveBlobLedger.BlobRow::transferred);
                if (anyTransferred) {
                    MigrationStageOutcome renormalized = normalize(work, normalizer, payloads, blobs, objectMapper,
                            issueReset);
                    issues.addAll(renormalized.issues());
                }
                return MigrationStageOutcome.ok(issues);
            }
        };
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
                                           MigrationPayloadStore payloads, ConfluenceArchiveBlobLedger blobs,
                                           ObjectMapper objectMapper, MigrationIssueReset issueReset) {
        MigrationPayloadStore.StoredPayload stored = payloads.require(work.itemId(), MigrationPayloadKind.SNAPSHOT);
        JsonNode snapshot;
        try {
            snapshot = objectMapper.readTree(stored.body());
        } catch (JsonProcessingException e) {
            throw MigrationStageException.permanent(ConfluenceDcIssues.SNAPSHOT_INVALID);
        }
        Map<String, ResolvedMigrationAsset> assets = new LinkedHashMap<>();
        for (ConfluenceArchiveBlobLedger.BlobRow row : blobs.forItem(work.jobId(), work.itemId())) {
            if (row.transferred() && ConfluenceArchiveBlobLedger.refOf(row.locatorJson()).current()) {
                ResolvedMigrationAsset asset = ConfluenceArchiveBlobLedger.asset(row);
                assets.put(asset.sourceExternalId(), asset);
            }
        }
        ConfluenceNormalizationResult result;
        try {
            result = normalizer.normalize(new ConfluenceNormalizationRequest(snapshot, work.sourceInstanceId(),
                    stored.createdAt(), work.sourceChecksum(), work.payloadRef(), assets));
        } catch (DocumentIrValidationException e) {
            if (issueReset != null) {
                return MigrationStageOutcome.ok(List.of(MigrationStageIssue.warning(
                        ConfluenceDcIssues.ATTACHMENT_REF_UNRESOLVED, "page:" + work.externalObjectId())));
            }
            throw new MigrationStageException(ConfluenceDcIssues.IR_INVALID, false, e);
        } catch (ConfluenceNormalizationException e) {
            if (issueReset != null) {
                return MigrationStageOutcome.ok(List.of(MigrationStageIssue.warning(
                        ConfluenceDcIssues.ATTACHMENT_REF_UNRESOLVED, "page:" + work.externalObjectId())));
            }
            throw new MigrationStageException(ConfluenceDcIssues.SNAPSHOT_INVALID, false, e);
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
