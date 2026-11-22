package com.platform.migrationservice.migration.confluence.comment;

import com.platform.migrationservice.migration.ImportKeys;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.migration.MigrationPayloadStore;
import com.platform.migrationservice.migration.confluence.handler.ConfluenceDcIssues;
import com.platform.migrationservice.migration.confluence.restriction.MigrationPrincipalResolver;
import com.platform.migrationservice.migration.model.MigrationObjectMapping;
import com.platform.migrationservice.migration.model.MigrationPayloadKind;
import com.platform.migrationservice.migration.repository.MigrationObjectMappingRepository;
import com.platform.migrationservice.migration.worker.MigrationObjectMappingWriter;
import com.platform.migrationservice.migration.worker.MigrationStageIssue;
import com.platform.migrationservice.migration.worker.MigrationStageWork;
import com.platform.migrationservice.wiki.WikiImportApi;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * EXTRACT가 받아 둔 원본 댓글을 대상 문서에 단다(M3 §5.2). RESOLVE에서 문서를 쓴 뒤에 돈다.
 *
 * 멱등의 근거는 object map의 {@code comment:{원본 id}} 행이다. 잡마다 item이 새로 생기므로
 * item에 붙은 payload로는 "지난 잡에서 이미 달았다"를 알 수 없다 — 재이관이 댓글을 두 벌로
 * 만드는 것이 이 단계에서 가장 흔한 사고다.
 *
 * 이미 옮긴 댓글은 **손대지 않는다**. 원본에서 수정된 댓글도 그대로 둔다 — 우리 쪽에서 사람이
 * 이어 단 대화를 이관이 덮어쓰는 것보다, 원본의 나중 수정이 반영되지 않는 편이 낫다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class MigrationCommentImporter {

    private final MigrationPayloadStore payloads;
    private final MigrationObjectMappingRepository mappings;
    private final MigrationObjectMappingWriter mappingWriter;
    private final WikiImportApi wiki;
    private final MigrationPrincipalResolver principals;
    private final ObjectMapper objectMapper;
    private final com.platform.migrationservice.wiki.WikiUploadClient wikiInfo;

    /**
     * @param requesterId 잡 요청자 — 원본 작성자를 우리 계정으로 못 찾은 댓글의 작성자 id가 된다
     *                    (그때만 원본 이름이 스냅샷 컬럼에 남는다)
     * @return 그 과정의 손실
     */
    public List<MigrationStageIssue> importComments(MigrationStageWork work, long pageId,
                                                    long requesterId) {
        List<MigrationCommentPayload.Entry> entries = read(work.itemId()).comments();
        if (entries.isEmpty()) {
            return List.of();
        }
        // 댓글마다 org를 왕복하지 않는다 — 한 문서의 대화는 같은 사람들이 반복해서 등장한다.
        principals.warmUp(entries.stream().map(MigrationCommentImporter::sourceUserOf).toList(),
                List.of());
        if (!wikiInfo.info(requesterId).legacy()) {
            return importBatched(work, pageId, requesterId, entries);
        }
        List<MigrationStageIssue> issues = new ArrayList<>();
        Map<String, Long> targetIds = existing(work, entries);

        // 최상위를 먼저 만든다 — 답글이 부모의 대상 id를 찾을 수 있어야 한다. 원본 목록 순서가
        // 작성 순이 아닐 수도 있어(사이트 설정) 순서에 기대지 않고 두 번 훑는다.
        for (MigrationCommentPayload.Entry entry : entries) {
            if (entry.parentId() == null) {
                create(work, pageId, requesterId, entry, null, targetIds, issues);
            }
        }
        for (MigrationCommentPayload.Entry entry : entries) {
            if (entry.parentId() == null) {
                continue;
            }
            Long parentTargetId = targetIds.get(entry.parentId());
            if (parentTargetId == null) {
                // 부모가 변환에 실패했거나 원본에서 사라졌다. 답글을 버리지 않고 최상위로 올린다 —
                // 자리를 잃는 것이 말을 잃는 것보다 낫다.
                issues.add(MigrationStageIssue.warning(ConfluenceDcIssues.COMMENT_REPLY_FLATTENED,
                        "comment:" + entry.id()));
            }
            create(work, pageId, requesterId, entry, parentTargetId, targetIds, issues);
        }
        return issues;
    }

    /** 한 요청 상한(E-2.6). */
    static final int BATCH = 200;

    /**
     * 배치 경로(E-2.6·S-07·S-43). 멱등은 위키의 댓글 키(import_origin)가 맡는다 — 같은 키는 EXISTING으로
     * 지나가고, 사람이 지운 댓글은 DELETED로 와서 되살리지 않는다. 그래서 댓글마다 "아직 있나"를 묻지 않는다.
     * 최상위를 먼저 보내고 답글은 parentImportKey로 부모를 가리킨다.
     */
    private List<MigrationStageIssue> importBatched(MigrationStageWork work, long pageId, long requesterId,
                                                    List<MigrationCommentPayload.Entry> entries) {
        List<MigrationStageIssue> issues = new ArrayList<>();
        java.util.Set<String> sendable = new java.util.HashSet<>();
        for (MigrationCommentPayload.Entry entry : entries) {
            if (entry.markdown() != null && !entry.markdown().trim().isEmpty()) {
                sendable.add(entry.id());
            } else {
                issues.add(MigrationStageIssue.warning(ConfluenceDcIssues.COMMENT_NOT_MIGRATED,
                        "comment:" + entry.id()));
            }
        }
        List<WikiImportApi.BatchComment> ordered = new ArrayList<>();
        Map<String, String> sourceIdByKey = new LinkedHashMap<>();
        for (boolean replies : new boolean[]{false, true}) {
            for (MigrationCommentPayload.Entry entry : entries) {
                if (!sendable.contains(entry.id()) || (entry.parentId() != null) != replies) {
                    continue;
                }
                String parentKey = null;
                if (entry.parentId() != null) {
                    if (sendable.contains(entry.parentId())) {
                        parentKey = ImportKeys.comment(work.provider(), work.sourceInstanceId(), entry.parentId());
                    } else {
                        issues.add(MigrationStageIssue.warning(ConfluenceDcIssues.COMMENT_REPLY_FLATTENED,
                                "comment:" + entry.id()));
                    }
                }
                Optional<Long> mappedAuthor = principals.resolveUser(sourceUserOf(entry));
                String key = ImportKeys.comment(work.provider(), work.sourceInstanceId(), entry.id());
                sourceIdByKey.put(key, entry.id());
                ordered.add(new WikiImportApi.BatchComment(key, null, parentKey, mappedAuthor.orElse(null),
                        mappedAuthor.isPresent() ? null : entry.authorName(), entry.markdown().trim(),
                        parseInstant(entry.createdAt())));
            }
        }
        for (int from = 0; from < ordered.size(); from += BATCH) {
            List<WikiImportApi.BatchCommentResult> results = wiki.createComments(requesterId, pageId,
                    ordered.subList(from, Math.min(ordered.size(), from + BATCH)));
            for (WikiImportApi.BatchCommentResult result : results) {
                String sourceId = sourceIdByKey.get(result.importKey());
                switch (result.outcome()) {
                    case "CREATED", "EXISTING" -> {
                        if (sourceId != null && result.commentId() != null) {
                            mappingWriter.upsertComment(work.provider(), work.sourceInstanceId(), sourceId,
                                    checksumOf(sourceId), result.commentId(), work.jobId());
                        }
                    }
                    case "DELETED" -> { } // 사람이 지웠다 — 되살리지 않는다(위키 판정).
                    default -> issues.add(MigrationStageIssue.warning(ConfluenceDcIssues.COMMENT_NOT_MIGRATED,
                            "comment:" + sourceId));
                }
            }
        }
        return issues;
    }

    private void create(MigrationStageWork work, long pageId, long requesterId,
                        MigrationCommentPayload.Entry entry, Long parentTargetId,
                        Map<String, Long> targetIds, List<MigrationStageIssue> issues) {
        if (targetIds.containsKey(entry.id())) {
            return; // 지난 잡에서 이미 달았다.
        }
        String body = entry.markdown() == null ? "" : entry.markdown().trim();
        if (body.isEmpty()) {
            issues.add(MigrationStageIssue.warning(ConfluenceDcIssues.COMMENT_NOT_MIGRATED,
                    "comment:" + entry.id()));
            return;
        }
        // 대조되면 그 사람이 쓴 댓글이 된다. 못 찾으면 잡 요청자 이름으로 달리되 원본 이름을
        // 스냅샷으로 남긴다 — 대조된 댓글까지 이름을 남기면 화면이 계속 "이관됨"으로 보인다.
        Optional<Long> mappedAuthor = principals.resolveUser(sourceUserOf(entry));
        long commentId;
        try {
            // authorId의 유무가 곧 "대조됐는가"다 — 못 찾았으면 비워 보내고 위키가 잡 요청자를
            // 작성자로 눕히면서 원본 이름을 표시 스냅샷으로 남긴다.
            commentId = wiki.createComment(requesterId, pageId, new WikiImportApi.NewComment(
                    parentTargetId, mappedAuthor.orElse(null),
                    mappedAuthor.isPresent() ? null : entry.authorName(),
                    body, parseInstant(entry.createdAt())));
        } catch (RuntimeException exception) {
            log.warn("원본 댓글을 옮기지 못했다: page={} comment={}", pageId, entry.id(), exception);
            issues.add(MigrationStageIssue.warning(ConfluenceDcIssues.COMMENT_NOT_MIGRATED,
                    "comment:" + entry.id()));
            return;
        }
        targetIds.put(entry.id(), commentId);
        mappingWriter.upsertComment(work.provider(), work.sourceInstanceId(), entry.id(),
                checksumOf(entry.id()), commentId, work.jobId());
    }

    /** 원본 댓글이 알려주는 사람. 이메일이 있으면 그것이 먼저 쓰인다. */
    private static MigrationPrincipalResolver.SourceUser sourceUserOf(MigrationCommentPayload.Entry entry) {
        return new MigrationPrincipalResolver.SourceUser(entry.authorName(), entry.authorName(),
                entry.authorEmail());
    }

    /**
     * 이미 옮겨 둔 댓글의 대상 id. 매핑은 있는데 댓글이 사라졌으면(사람이 지웠다) 없는 것으로
     * 본다 — 다시 달아 준다. 지운 댓글이 되살아나는 것이 마음에 걸리지만, 그 판단을 하려면
     * "지웠다"와 "옮기다 실패했다"를 구분할 근거가 있어야 하고 지금은 없다.
     */
    private Map<String, Long> existing(MigrationStageWork work,
                                       List<MigrationCommentPayload.Entry> entries) {
        Map<String, Long> found = new LinkedHashMap<>();
        for (MigrationCommentPayload.Entry entry : entries) {
            mappings.findBySourceKey(MigrationObjectMapping.sourceKeyFor(work.provider(),
                            work.sourceInstanceId(), MigrationObjectMapping.commentObjectId(entry.id())))
                    .map(MigrationObjectMapping::getTargetCommentId)
                    .filter(id -> id != null && wiki.commentExists(work.requestedBy(), id))
                    .ifPresent(id -> found.put(entry.id(), id));
        }
        return found;
    }

    private MigrationCommentPayload read(long itemId) {
        return payloads.read(itemId, MigrationPayloadKind.COMMENTS)
                .map(payload -> {
                    try {
                        return objectMapper.readValue(payload.body(), MigrationCommentPayload.class);
                    } catch (JsonProcessingException exception) {
                        // 형식을 못 읽으면 없는 것으로 본다 — 깨진 목록으로 절반만 다는 것보다 낫다.
                        return MigrationCommentPayload.empty();
                    }
                })
                .orElseGet(MigrationCommentPayload::empty);
    }

    /** 원본 시각을 못 읽으면 지금으로 둔다 — 시각 하나 때문에 댓글을 통째로 버리지 않는다. */
    private static Instant parseInstant(String value) {
        if (value == null || value.isBlank()) {
            return Instant.now();
        }
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException exception) {
            return Instant.now();
        }
    }

    /** 매핑 행의 checksum 자리. 댓글은 내용이 바뀌어도 다시 쓰지 않으므로 id만으로 결정한다. */
    private static String checksumOf(String sourceCommentId) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(
                    ("comment:" + sourceCommentId).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256을 사용할 수 없습니다", exception);
        }
    }
}
