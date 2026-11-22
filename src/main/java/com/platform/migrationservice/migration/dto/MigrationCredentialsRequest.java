package com.platform.migrationservice.migration.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 잡이 끝나 파기한 원본 비밀(DC·노션 토큰, S3 자격증명 JSON)을 다시 넣는다 — 재시도·델타 전. */
public record MigrationCredentialsRequest(@NotBlank @Size(max = 16384) String secret) {
}
