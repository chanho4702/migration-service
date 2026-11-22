package com.platform.migrationservice.migration.model;

public enum MigrationJobStatus {
    PENDING,
    RUNNING,
    /** 관리자가 일시정지했다(전환일 운영). 워커가 새로 집지 않는다 — 진행 중이던 항목은 끝까지 간다. */
    PAUSED,
    COMPLETED,
    /** 승인된 손실·지원 불가 요소만 남기고 끝났다(W5가 판정을 붙인다). */
    COMPLETED_WITH_WARNINGS,
    FAILED,
    CANCELLED;

    public boolean isTerminal() {
        return this == COMPLETED || this == COMPLETED_WITH_WARNINGS || this == FAILED || this == CANCELLED;
    }
}
