package com.platform.migrationservice.migration.notion.export;

import com.platform.migrationservice.migration.normalization.MigrationNormalizationIssue;

import java.util.List;

/**
 * 발견(1차 훑기) 결과. 이슈는 표본만 담고 코드별 총수는 {@code issueTotal}에 센다 — 수백만 엔트리에서
 * 이슈 목록이 힙을 채우지 않게.
 *
 * @param parts          파트 수
 * @param entries        디렉터리를 뺀 엔트리 수
 * @param pages          페이지 HTML 수(사이트맵 제외)
 * @param assets         페이지가 아닌 파일 수
 * @param declaredBytes  선언 압축 해제 총량(첨부 전송량 추정·진행률 분모)
 * @param sitemapPresent 루트 {@code index.html}을 찾아 부모 정보에 반영했는가
 * @param issues         이슈 표본(최대 {@link NotionExportScanner#ISSUE_SAMPLE_LIMIT})
 * @param issueTotal     표본에 안 담긴 것까지 센 이슈 총수
 */
public record NotionExportScanSummary(int parts, long entries, long pages, long assets, long declaredBytes,
                                      boolean sitemapPresent, List<MigrationNormalizationIssue> issues,
                                      long issueTotal) {
}
