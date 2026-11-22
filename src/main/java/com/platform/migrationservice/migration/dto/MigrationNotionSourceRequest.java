package com.platform.migrationservice.migration.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/** 노션 API 원본(NOTION). 토큰은 암호화돼 저장되고 응답에 다시 나오지 않는다. */
public record MigrationNotionSourceRequest(
        @NotBlank @Size(max = 4096) String token,
        @Size(max = 1000) List<@Size(max = 64) String> rootPageIds) {
}
