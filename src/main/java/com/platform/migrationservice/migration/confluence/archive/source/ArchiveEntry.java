package com.platform.migrationservice.migration.confluence.archive.source;

/**
 * 아카이브 안 파일 하나. 바이트는 담지 않는다 — {@link ArchiveSource#open(ArchiveEntry)}로 스트림을 연다.
 *
 * @param name           아카이브 안의 정규 경로(`/` 구분, 안전 검사 통과)
 * @param size           풀린 크기(선언값). 디렉터리 소스는 실제 파일 크기
 * @param compressedSize 압축 크기. 디렉터리 소스는 size와 같다
 * @param crc            CRC-32. 모르면 -1
 * @param handle         소스 내부 위치(zip은 중앙 디렉터리 레코드 오프셋). 소스 밖에서 해석하지 않는다
 */
public record ArchiveEntry(String name, long size, long compressedSize, long crc, long handle) {
}
