package com.platform.migrationservice.migration.dto;

import java.time.Instant;
import java.util.List;

/**
 * 대조 리포트(E-1 {@code GET /{id}/reconciliation}). status = RUNNING(계산 중 — rows 비었을 수 있음) | READY | FAILED.
 * rows의 metric = PAGES | ATTACHMENTS | BYTES. gap = 원장 완료인데 위키에서 못 찾았거나(크기·sha256 다름) 어긋난 수.
 * explained = 위키 차이가 0이고 원본 인벤토리가 원장 결말(완료·데드레터·건너뜀)로 전부 설명된다.
 * 차이 표본은 이슈(RECONCILIATION_GAP·RECONCILIATION_ORPHAN)로 본다.
 */
public record MigrationReconciliationResponse(String status, Instant generatedAt, List<Row> rows, long gapCount,
                                              boolean explained, String error) {

    public record Row(String metric, long source, long ledgerDone, long ledgerDeadLetter, long ledgerSkipped,
                      long wiki, long gap) {
    }
}
