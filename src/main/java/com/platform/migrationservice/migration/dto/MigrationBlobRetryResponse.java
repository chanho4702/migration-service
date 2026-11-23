package com.platform.migrationservice.migration.dto;

/**
 * 첨부 재시도 결과. accepted=true(HTTP 202)면 대상이 많아 백그라운드에서 처리 중이다 — estimated는 시작 시점 대상 수,
 * affectedBlobs·affectedItems는 0이고 진행은 {@code /status}로 본다. 그 밖(200)에는 되돌린 첨부·문서 수.
 */
public record MigrationBlobRetryResponse(boolean accepted, long estimated, long affectedBlobs, long affectedItems,
                                         String jobStatus) {
}
