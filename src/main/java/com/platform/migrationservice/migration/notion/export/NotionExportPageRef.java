package com.platform.migrationservice.migration.notion.export;

/**
 * 발견 단계가 원장에 넘길 페이지 한 건. 원장 항목 하나가 된다.
 *
 * @param path        정본 아카이브 경로(페이지 HTML)
 * @param pageId      정본 UUID — 파일명 후보 또는 합성 id(아래 플래그). 정규화 때 {@code <article id>}로 확정
 * @param syntheticId 파일명에 id가 없어 경로에서 만든 id인가
 * @param title       파일명에서 뗀 잠정 제목(정규화 때 HTML {@code <title>}로 확정)
 * @param parentId    부모 페이지 id — 루트면 null. 사이트맵 &gt; 디렉터리 구조 순으로 정한다
 * @param depth       루트 = 0. 부모가 먼저 쓰이도록 원장이 정렬·DEFERRED에 쓴다
 * @param locator     HTML 엔트리 좌표
 */
public record NotionExportPageRef(String path, String pageId, boolean syntheticId, String title,
                                  String parentId, int depth, ZipEntryLocator locator) {
}
