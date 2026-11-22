package com.platform.migrationservice.migration.dto;

import java.time.Instant;

/** 마운트 루트 아래 항목 하나(E-1 {@code GET /sources/archives}). path는 루트 기준 상대경로. */
public record MigrationArchiveEntry(String name, String path, Type type, long sizeBytes, Instant modifiedAt) {
    public enum Type { DIRECTORY, FILE }
}
