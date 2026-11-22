package com.platform.migrationservice.migration.notion.api;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 블록 트리 수집 결과를 받는 포트. {@code NotionPageSnapshotNormalizer}의 입력 형태(부모 블록 id별
 * 원본 list 응답 배열)를 그대로 쌓는다 — 페이지네이션 누락을 변환 전에 검출할 수 있게 응답을 합치지
 * 않는다.
 *
 * <p>기본 구현은 {@link InMemoryNotionSnapshot}. 몇 주짜리 잡에서 큰 페이지를 이어 받으려면 엔진
 * 페이로드 저장소(gzip 파일, 결정 D-05)에 응답을 하나씩 덧붙이는 구현을 끼우고, 크롤러 체크포인트
 * ({@link NotionCrawlState})만 원장에 저장한다.</p>
 */
public interface NotionSnapshotSink {

    void page(JsonNode page);

    /** {@code parentId}의 다음 list 응답 한 장(순서대로 들어온다). */
    void children(String parentId, JsonNode response);
}
