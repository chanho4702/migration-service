package com.platform.migrationservice.migration.dto;

import jakarta.validation.constraints.NotNull;

/** 실행 시작. FULL = 1차 대량(기존 /start와 같다), DELTA = 변경분(W6). */
public record MigrationRunRequest(@NotNull Type type) {
    public enum Type { FULL, DELTA }
}
