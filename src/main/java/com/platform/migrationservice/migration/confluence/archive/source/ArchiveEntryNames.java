package com.platform.migrationservice.migration.confluence.archive.source;

/**
 * 아카이브 엔트리 이름 안전 검사(zip slip 방지). 거부 규칙:
 * 빈 이름, 절대 경로(`/`, `\`, 드라이브 문자 `C:`), 역슬래시, NUL·제어 문자, `.`/`..` 세그먼트, 빈 세그먼트(`a//b`).
 *
 * 역슬래시를 구분자로 고쳐 받아 주지 않는다 — 윈도 도구가 만든 zip이라도 컨플루언스 내보내기는
 * `/`를 쓰고, 고쳐 받기 시작하면 `..\..`가 빠져나갈 길이 생긴다.
 */
public final class ArchiveEntryNames {

    private ArchiveEntryNames() {
    }

    public static boolean isSafe(String name) {
        if (name == null || name.isEmpty() || name.length() > 4096) {
            return false;
        }
        if (name.charAt(0) == '/' || name.indexOf('\\') >= 0) {
            return false;
        }
        if (name.length() >= 2 && name.charAt(1) == ':') {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return false;
            }
        }
        String body = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
        for (String segment : body.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                return false;
            }
        }
        return true;
    }

    /** 64비트 FNV-1a — 이름 색인 키. 충돌은 조회 때 이름 대조로 거른다. */
    public static long hash(String name) {
        long h = 0xcbf29ce484222325L;
        byte[] bytes = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        for (byte b : bytes) {
            h ^= (b & 0xff);
            h *= 0x100000001b3L;
        }
        return h;
    }
}
