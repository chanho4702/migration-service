package com.platform.migrationservice.migration.notion.export.html;

/**
 * 페이지가 참조하는 아카이브 안 파일 하나(이미지·첨부·커스텀 아이콘).
 *
 * <p>호출자(엔진 핸들러)가 이 경로를 색인에서 찾아 blob 원장에 올리고, 전송이 끝나 위키가 준
 * mediaId·체크섬을 {@code ResolvedMigrationAsset}으로 돌려주면 정규화가 그 값을 IR 자산으로 쓴다
 * — API 정규화기(블록 id 키)와 같은 2단계이고, 키만 아카이브 경로다.</p>
 *
 * @param path  정본 아카이브 경로
 * @param image {@code <img>}로 참조됐는가(아니면 링크된 파일)
 * @param label 링크 텍스트·캡션(파일명 대용, 없으면 빈 문자열)
 */
public record NotionHtmlAssetRef(String path, boolean image, String label) {
}
