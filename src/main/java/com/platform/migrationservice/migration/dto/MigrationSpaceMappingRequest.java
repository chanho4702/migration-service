package com.platform.migrationservice.migration.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 원본 스페이스 → 대상. 기존 스페이스(targetSpaceId) 또는 새로 만들 스페이스(createSpace) 중 하나.
 * 새로 만들기는 전역 관리자만 할 수 있다(스페이스 생성은 W3의 위키 import API가 한다).
 */
public record MigrationSpaceMappingRequest(
        @NotBlank @Size(max = 255) String sourceSpaceKey,
        Long targetSpaceId,
        @Valid CreateSpace createSpace) {

    public record CreateSpace(@NotBlank @Size(max = 64) String key, @NotBlank @Size(max = 255) String name) {
    }
}
