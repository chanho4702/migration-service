package com.platform.migrationservice.migration.dto;

import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.model.MigrationProvider;

import java.time.Instant;
import java.util.Map;

/**
 * 폴링 전용 상태(E-1 {@code GET /{id}/status}). 집계 테이블·최신 진행 스냅샷만 읽어 항목 수와 무관하게 가볍다
 * (AC-1.1 상태 API p95 < 200ms, AC-F.1).
 */
public record MigrationJobStatusResponse(
        Long id,
        MigrationProvider provider,
        MigrationJobStatus status,
        /** 실행 중 일시 상태: null | RATE_LIMIT | CAPACITY | ADMIN */
        String pausedReason,
        Discovery discovery,
        Kind pages,
        Kind blobs,
        Progress progress,
        Throttle throttle,
        Staging staging,
        Issues issues,
        Instant startedAt,
        Instant completedAt,
        /** 마무리 중이면 null | LINK_FIXUP | RECONCILING | REINDEXING — status는 RUNNING, 화면은 "마무리 중"으로. */
        String finalizePhase,
        /** 마무리 중일 때 예정 결말(COMPLETED | COMPLETED_WITH_WARNINGS | FAILED), 아니면 null. */
        String intendedStatus) {

    public record Discovery(String state, String error, Instant startedAt, Instant finishedAt, long discovered) {
    }

    /** byStatus·byStage 키는 MigrationItemStatus·MigrationStage 이름. bytes는 blob만 의미가 있다. */
    public record Kind(long total, Map<String, Long> byStatus, Map<String, Long> byStage, long bytesTotal,
                       long bytesDone) {
    }

    /** 처리율은 초당. etaSeconds는 바이트·항목 중 느린 쪽(모르면 null). */
    public record Progress(Instant sampledAt, long itemsDone, long itemsTotal, long bytesDone, long bytesTotal,
                           double itemsPerSecondShort, double itemsPerSecondLong, double bytesPerSecondShort,
                           double bytesPerSecondLong, Long etaSeconds) {
    }

    /** 원본이 속도를 제한 중이면 pausedUntil(그때까지 모든 노드가 쉰다). rateFactor는 AIMD 계수(0.1~1). */
    public record Throttle(String sourceRef, Instant pausedUntil, Double rateFactor) {
    }

    public record Staging(long usedBytes, long limitBytes, long freeBytes, long totalBytes, boolean acceptingBytes) {
    }

    public record Issues(long errors, long warnings, long infos) {
    }
}
