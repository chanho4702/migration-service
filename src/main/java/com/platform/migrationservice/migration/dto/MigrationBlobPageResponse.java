package com.platform.migrationservice.migration.dto;

import java.util.List;

public record MigrationBlobPageResponse(List<MigrationBlobResponse> items, int size, long total, Long nextAfter) {
}
