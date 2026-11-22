package com.platform.migrationservice.migration.notion.export;

/**
 * 내보내기 파트 하나와 그 매니페스트 값.
 *
 * <p>파트 이름(`Export-…-Part-1.zip`)과 분할 경계는 안정된 계약이 아니다(Codex) — 순번은 파일명에서
 * 추측하지 않고 잡 입력 매니페스트로 받는다. 크기는 열 때 바로 대조하고, sha256은 2TB를 한 번 더
 * 읽는 비용이 들어 {@link NotionExportArchive#verifyChecksums()}로 따로 돌린다(프리플라이트 옵션).</p>
 *
 * @param ordinal        1부터 시작하는 순번
 * @param source         바이트 출처(마운트 파일·S3 Range 어댑터)
 * @param expectedSize   매니페스트 크기(모르면 null)
 * @param expectedSha256 매니페스트 sha256 소문자 hex(모르면 null)
 */
public record NotionExportPart(int ordinal, ArchiveSource source, Long expectedSize, String expectedSha256) {

    public NotionExportPart {
        if (ordinal < 1) {
            throw new IllegalArgumentException("ordinal starts at 1");
        }
        if (source == null) {
            throw new IllegalArgumentException("source is required");
        }
    }
}
