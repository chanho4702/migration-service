package com.platform.migrationservice.migration.ledger;

import com.platform.migrationservice.migration.model.MigrationStage;

import java.time.Instant;

/** claim이 돌려준 항목 한 행(점유 직후 값). */
public record ClaimedItem(
        long jobId,
        long id,
        String claimToken,
        MigrationStage stage,
        String externalObjectId,
        String sourceVersion,
        String sourceChecksum,
        String payloadRef,
        Long targetPageId,
        Integer siblingOrder,
        int retryCount,
        Instant deferredSince,
        Instant leaseExpiresAt) {
}
