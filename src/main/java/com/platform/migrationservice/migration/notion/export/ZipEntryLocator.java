package com.platform.migrationservice.migration.notion.export;

import java.util.Locale;

/**
 * zip 엔트리 하나를 다시 열기 위한 최소 좌표. 원장(blob locator)에 문자열로 실을 수 있다.
 *
 * <p>엔트리 이름은 싣지 않는다 — 이름은 색인 키이고, 바이트를 여는 데는 파트 순번과 로컬 헤더
 * 오프셋이면 충분하다. 수백만 엔트리를 들고 있어도 힙이 이름 문자열로 차지 않게 하려는 것이다.</p>
 *
 * @param part              파트 순번(매니페스트 기준 1부터)
 * @param localHeaderOffset 로컬 파일 헤더 오프셋
 * @param compressedSize    압축 크기
 * @param size              선언 압축 해제 크기
 * @param method            0 = STORED, 8 = DEFLATED
 * @param crc32             선언 CRC-32(부호 없는 32비트)
 */
public record ZipEntryLocator(int part, long localHeaderOffset, long compressedSize, long size,
                              int method, long crc32) {

    private static final String PREFIX = "notion-export:";

    /** 원장 문자열 형태 — {@code notion-export:p=1;o=123;c=10;s=20;m=8;crc=abcd}. */
    public String toLocatorString() {
        return PREFIX + "p=" + part + ";o=" + localHeaderOffset + ";c=" + compressedSize
                + ";s=" + size + ";m=" + method + ";crc=" + Long.toHexString(crc32);
    }

    public static ZipEntryLocator parse(String value) {
        if (value == null || !value.startsWith(PREFIX)) {
            throw new IllegalArgumentException("not a notion export locator");
        }
        int part = -1;
        long offset = -1;
        long compressed = -1;
        long size = -1;
        int method = -1;
        long crc = -1;
        for (String pair : value.substring(PREFIX.length()).split(";")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException("malformed locator");
            }
            String key = pair.substring(0, eq).toLowerCase(Locale.ROOT);
            String raw = pair.substring(eq + 1);
            switch (key) {
                case "p" -> part = Integer.parseInt(raw);
                case "o" -> offset = Long.parseLong(raw);
                case "c" -> compressed = Long.parseLong(raw);
                case "s" -> size = Long.parseLong(raw);
                case "m" -> method = Integer.parseInt(raw);
                case "crc" -> crc = Long.parseLong(raw, 16);
                default -> throw new IllegalArgumentException("unknown locator field");
            }
        }
        if (part < 1 || offset < 0 || compressed < 0 || size < 0 || method < 0 || crc < 0) {
            throw new IllegalArgumentException("incomplete locator");
        }
        return new ZipEntryLocator(part, offset, compressed, size, method, crc);
    }
}
