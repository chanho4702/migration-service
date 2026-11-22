package com.platform.migrationservice.migration.dto;

import com.platform.migrationservice.migration.model.MigrationProvider;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

/** 잡 만들기 전 점검(E-1 {@code POST /sources/preflight}). 원본 칸은 잡 생성과 같은 모양이다. */
public record MigrationPreflightRequest(
        @NotNull MigrationProvider provider,
        @Valid MigrationSourceRequest source,
        @Valid MigrationLocationRequest location,
        @Valid MigrationNotionSourceRequest notion,
        /** 예상 원본 크기(바이트, 선택) — 2TB급이면 s3mock 경고를 올린다. */
        Long expectedBytes,
        /** 옮길 지난 버전 수(선택) — 위키 리비전 보관 개수를 넘으면 막는다(S-51). */
        Integer historyVersions) {
}
