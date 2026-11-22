package com.platform.migrationservice.migration.model;

/**
 * 항목·blob 공통 상태. 집을 수 있는 것은 {@link #isClaimable()} 셋이고, 셋 다 ready_at이 지나야 집힌다.
 */
public enum MigrationItemStatus {
    PENDING,
    RUNNING,
    /** 재시도 가능한 실패 뒤 백오프 대기. 시도 횟수를 소모했다. */
    RETRY_WAIT,
    /**
     * 시도 횟수를 소모하지 않는 대기 — 원본·위키 속도 제한(THROTTLED)이나 부모 문서 대기(PARENT_PENDING).
     * 어느 쪽인지는 last_error_code가 말한다.
     */
    DEFERRED,
    COMPLETED,
    DEAD_LETTER,
    /** 관리자가 사유와 함께 건너뛰었다(W5). */
    SKIPPED;

    public boolean isClaimable() {
        return this == PENDING || this == RETRY_WAIT || this == DEFERRED;
    }

    public boolean isActive() {
        return isClaimable() || this == RUNNING;
    }
}
