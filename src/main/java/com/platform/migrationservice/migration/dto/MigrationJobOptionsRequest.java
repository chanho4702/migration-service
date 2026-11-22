package com.platform.migrationservice.migration.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * 잡 옵션. 비우면 기본값(10_planner_spec §C·D).
 *
 * @param historyVersions    옮길 지난 버전 수(기본 10, 0~100 — 위키 keep-count 이하, D-11)
 * @param attachmentVersions 첨부 이력판: LATEST(기본) | ALL (D-10)
 * @param deferIndexing      색인 보류(기본 true) — 잡 끝에 스페이스 재색인 1건(W3)
 * @param propagateDeletes   원본 삭제 전파: REPORT(기본) | TRASH (D-07, W6)
 * @param forgetCredentials  잡 완료·취소 시 원본 자격증명 파기(기본 true, C-8)
 * @param sourceRateLimit    원본 예산(초당 요청). DC 기본 20·상한 200, 노션 기본 2.5·상한 3
 */
public record MigrationJobOptionsRequest(
        @Min(0) @Max(100) Integer historyVersions,
        AttachmentVersions attachmentVersions,
        Boolean deferIndexing,
        PropagateDeletes propagateDeletes,
        Boolean forgetCredentials,
        @DecimalMin("0.1") @DecimalMax("200") Double sourceRateLimit) {

    public enum AttachmentVersions { LATEST, ALL }

    public enum PropagateDeletes { REPORT, TRASH }
}
