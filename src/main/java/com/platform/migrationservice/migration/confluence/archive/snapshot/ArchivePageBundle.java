package com.platform.migrationservice.migration.confluence.archive.snapshot;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.confluence.archive.ArchiveIssue;

import java.util.List;

/**
 * 아카이브에서 조립한 문서 하나 — EXTRACT가 DC REST로 받던 것과 같은 모양이다.
 *
 * @param snapshot    스냅샷 v1(`confluence-page-snapshot-v1.json` 형태, {@code ConfluenceDcExtractHandler.trim} 출력과 같은 필드).
 *                    그대로 SNAPSHOT payload로 쓰면 기존 NORMALIZE가 받는다
 * @param comments    DC REST `child/comment` 결과 항목과 같은 모양(id·ancestors·body.storage·history·extensions)
 * @param history     DC REST 지난 버전(`?status=historical&version=N`) 응답과 같은 모양, 오래된 것부터
 * @param attachments 현재본 첨부(+ 요청 시 이전 버전)
 * @param issues      조립 중 손실·경고
 */
public record ArchivePageBundle(String pageId, String spaceKey, ObjectNode snapshot, List<ObjectNode> comments,
                                List<ObjectNode> history, List<ArchiveAttachmentRef> attachments,
                                List<ArchiveIssue> issues) {

    public ArchivePageBundle {
        comments = List.copyOf(comments);
        history = List.copyOf(history);
        attachments = List.copyOf(attachments);
        issues = List.copyOf(issues);
    }
}
