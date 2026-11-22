package com.platform.migrationservice.migration.model;

import com.fasterxml.jackson.annotation.JsonAlias;

/**
 * 이관 원본의 종류(공급자). 공급자마다 발견기·단계 handler·blob handler 세트가 따로 붙는다
 * (`MigrationStageHandlerRegistry`, `MigrationDiscoverySourceRegistry`, `MigrationBlobHandlerRegistry`).
 *
 * <p>{@link #NOTION}은 노션 **API** 공급자다. 이름을 NOTION_API로 바꾸지 않는 이유는 object map의
 * source_key 해시에 공급자 이름이 들어가 있어서다 — 바꾸면 옛 매핑과 갈라진다. 요청 JSON은 `NOTION_API`도
 * 받는다(별칭).
 */
public enum MigrationProvider {
    /** 노션 API(통합 토큰). 소규모·델타 경로(W8). */
    @JsonAlias("NOTION_API")
    NOTION,
    /** 컨플루언스 Server/DC REST. 소·중규모와 모든 델타(W1·W6). */
    CONFLUENCE_DC,
    /** 컨플루언스 사이트/스페이스 XML 백업 zip(entities.xml + attachments/). 대량 1차 주력(W4). */
    CONFLUENCE_ARCHIVE,
    /** 노션 워크스페이스 내보내기 zip(HTML, 멀티파트). 노션 대량 1차(W7). */
    NOTION_EXPORT
}
