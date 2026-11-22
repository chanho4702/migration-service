package com.platform.migrationservice.migration.notion.export;

/**
 * 압축 폭탄·과대 입력 가드. 전부 설정 가능하고, 기본값은 S2T 규모 가정(기획 §A)을 넉넉히 덮는다.
 *
 * @param maxEntriesPerPart     파트 하나의 중앙 디렉터리 엔트리 수 상한
 * @param maxEntryBytes         엔트리 하나의 선언 압축 해제 크기 상한(단일 첨부 수십 GB까지)
 * @param maxTotalBytes         전 파트 선언 압축 해제 총량 상한
 * @param maxCompressionRatio   선언 크기 / 압축 크기 상한 — {@code ratioFloorBytes} 이상인 엔트리에만 적용
 * @param ratioFloorBytes       압축률 검사를 시작하는 크기(작은 파일은 빈 줄만으로도 비율이 크다)
 * @param maxNameBytes          엔트리 이름 바이트 상한
 * @param maxHtmlBytes          페이지 HTML 하나를 DOM으로 올리는 상한(jsoup은 문서를 통째로 읽는다)
 */
public record NotionExportLimits(
        long maxEntriesPerPart,
        long maxEntryBytes,
        long maxTotalBytes,
        long maxCompressionRatio,
        long ratioFloorBytes,
        int maxNameBytes,
        long maxHtmlBytes) {

    public NotionExportLimits {
        if (maxEntriesPerPart <= 0 || maxEntryBytes <= 0 || maxTotalBytes <= 0
                || maxCompressionRatio <= 0 || ratioFloorBytes < 0 || maxNameBytes <= 0 || maxHtmlBytes <= 0) {
            throw new IllegalArgumentException("limits must be positive");
        }
    }

    public static NotionExportLimits defaults() {
        return new NotionExportLimits(
                10_000_000L,
                100L * 1024 * 1024 * 1024,          // 100 GiB
                64L * 1024 * 1024 * 1024 * 1024,    // 64 TiB
                1_000L,
                16L * 1024 * 1024,                  // 16 MiB
                8 * 1024,
                64L * 1024 * 1024);                 // 64 MiB
    }
}
