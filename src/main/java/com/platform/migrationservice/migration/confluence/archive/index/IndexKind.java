package com.platform.migrationservice.migration.confluence.archive.index;

import com.platform.migrationservice.migration.confluence.archive.source.ArchiveEntryNames;

import java.util.Locale;

/**
 * 색인 행의 종류. 키 long = 종류(상위 8비트) | 값(하위 56비트).
 * 값은 숫자 id면 그대로(컨플루언스 id는 2^56보다 훨씬 작다), 아니면(사용자 key·스페이스 키) 이름 해시다.
 * 해시 충돌은 조회한 레코드의 실제 id·참조를 대조해 거른다 — 그래서 색인 결과는 늘 "후보"다.
 */
public enum IndexKind {
    /** Page·BlogPost·Comment·Attachment — 같은 content 테이블이라 id가 겹치지 않는다. */
    CONTENT(1),
    SPACE(2),
    USER(3),
    LABEL(4),
    /** crowd 사용자(사이트 내보내기) — lowerName으로 찾는다. 표시 이름·이메일의 출처다. */
    CROWD_USER(5),
    SPACE_BY_KEY(6),
    BODY_OF(10),
    ATTACHMENT_OF(11),
    COMMENT_OF(12),
    LABELLING_OF(13),
    PERMISSION_SET_OF(14),
    PERMISSION_OF_SET(15),
    PROPERTY_OF(16),
    /** originalVersion → 지난 버전 객체(페이지 이력판·첨부 이전 버전·댓글 이전 버전). */
    VERSION_OF(17),
    /** 현재본 페이지·블로그 — 발견(intake) 순회용. id 순서로 흐른다. */
    CURRENT_PAGE(20);

    private static final long MASK = (1L << 56) - 1;

    private final int code;

    IndexKind(int code) {
        this.code = code;
    }

    public long key(String value) {
        return ((long) code << 56) | valueBits(value);
    }

    /** 이 종류의 키 범위 [min, max]. */
    public long min() {
        return (long) code << 56;
    }

    public long max() {
        return ((long) code << 56) | MASK;
    }

    static long valueBits(String value) {
        if (value == null) {
            return 0;
        }
        String v = value.trim();
        if (!v.isEmpty() && v.length() <= 16 && v.chars().allMatch(Character::isDigit)) {
            long n = Long.parseLong(v);
            if (n <= MASK) {
                return n;
            }
        }
        return ArchiveEntryNames.hash(v.toLowerCase(Locale.ROOT)) & MASK;
    }
}
