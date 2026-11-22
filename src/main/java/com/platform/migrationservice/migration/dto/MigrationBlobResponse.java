package com.platform.migrationservice.migration.dto;

import com.platform.migrationservice.migration.model.MigrationItemStatus;

import java.time.Instant;

/** 첨부 원장 한 행(E-1 {@code GET /{id}/blobs}). 원본 위치(locator)는 싣지 않는다. */
public record MigrationBlobResponse(Long id, Long itemId, String filename, String mediaType, Long declaredSize,
                                    long transferredBytes, String stage, MigrationItemStatus status, int retryCount,
                                    Instant nextAttemptAt, Long targetAttachmentId, String lastErrorCode) {
}
