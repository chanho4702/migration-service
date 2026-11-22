package com.platform.migrationservice.migration.model;

/** 비동기 발견의 상태(S-24). 잡 상태와 별개로 움직인다 — 발견 중에도 잡은 PENDING이다. */
public enum MigrationDiscoveryState {
    IDLE,
    RUNNING,
    DONE,
    FAILED
}
