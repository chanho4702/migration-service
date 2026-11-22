package com.platform.migrationservice.migration.dto;

import java.util.List;

/** rootConfigured=false면 서버에 원본 디렉터리가 마운트돼 있지 않다(운영 설정 필요). */
public record MigrationArchiveListResponse(boolean rootConfigured, String path, List<MigrationArchiveEntry> entries,
                                           boolean truncated) {
}
