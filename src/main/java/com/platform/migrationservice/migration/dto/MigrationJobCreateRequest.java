package com.platform.migrationservice.migration.dto;

import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationProvider;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 잡 생성. 원본은 공급자별로 하나만 채운다.
 * <ul>
 *   <li>CONFLUENCE_DC → {@code source}(baseUrl·spaceKey·token). sourceInstanceId를 비우면 baseUrl 호스트.</li>
 *   <li>CONFLUENCE_ARCHIVE·NOTION_EXPORT → {@code location}. sourceInstanceId 필수(원본 사이트 호스트·워크스페이스
 *       식별자 — 나중의 REST/API 델타와 같은 값을 써야 이어진다).</li>
 *   <li>NOTION(=NOTION_API) → {@code notion}. sourceInstanceId 필수(워크스페이스 id).</li>
 * </ul>
 */
public record MigrationJobCreateRequest(
        @NotNull MigrationProvider provider,
        @Size(max = 255) String sourceInstanceId,
        /** 기존 대상 스페이스. 비우면 spaceMappings가 있어야 한다(새 스페이스만 만드는 잡 — createSpace 매핑). */
        Long targetSpaceId,
        @NotNull MigrationJobMode mode,
        @Valid MigrationSourceRequest source,
        @Valid MigrationLocationRequest location,
        @Valid MigrationNotionSourceRequest notion,
        @Valid @Size(max = 2000) List<MigrationSpaceMappingRequest> spaceMappings,
        @Valid MigrationJobOptionsRequest options) {

    /** 예전 5필드 생성자(DC 전용 호출부·테스트 호환). */
    public MigrationJobCreateRequest(MigrationProvider provider, String sourceInstanceId, Long targetSpaceId,
                                     MigrationJobMode mode, MigrationSourceRequest source) {
        this(provider, sourceInstanceId, targetSpaceId, mode, source, null, null, null, null);
    }
}
