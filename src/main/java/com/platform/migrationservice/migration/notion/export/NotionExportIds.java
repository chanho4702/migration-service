package com.platform.migrationservice.migration.notion.export;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 노션 id 표기 정리. 내보내기 파일명 끝의 32자리 16진수는 노션 페이지 id <b>후보</b>다.
 *
 * <p>공식 계약이 아니다(기획 R-12, Codex). 그래서 이 값은 발견 단계의 잠정 키로만 쓰고, 페이지를
 * 읽을 때 HTML의 {@code <article id>}(노션이 페이지 블록 id를 그대로 싣는다)와 대조한다. 노션 API
 * 델타와 object map을 공유하려면 키가 API의 페이지 id와 같아야 하므로, 정본은 대시 있는 소문자
 * UUID로 맞춘다.</p>
 */
public final class NotionExportIds {

    /** `제목 0123…cdef` 또는 `제목 0123…cdef.html` — 공백 뒤 32hex가 이름 끝에 올 때만. */
    private static final Pattern SUFFIX = Pattern.compile("(?:^|[ _-])([0-9a-fA-F]{32})$");
    private static final Pattern DASHED = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Pattern COMPACT = Pattern.compile("^[0-9a-fA-F]{32}$");

    private NotionExportIds() {
    }

    /** 파일·폴더 이름(확장자 포함 가능)에서 id 후보. */
    public static Optional<String> fromName(String name) {
        String stem = stripExtension(name);
        Matcher matcher = SUFFIX.matcher(stem);
        if (!matcher.find()) {
            return Optional.empty();
        }
        return Optional.of(dashed(matcher.group(1)));
    }

    /** id 후보를 뗀 제목. 후보가 없으면 확장자만 뗀다. */
    public static String titleFromName(String name) {
        String stem = stripExtension(name);
        Matcher matcher = SUFFIX.matcher(stem);
        String title = matcher.find() ? stem.substring(0, matcher.start()) : stem;
        title = title.strip();
        return title.isEmpty() ? stem : title;
    }

    /** 대시 유무와 대소문자를 가리지 않고 정본 UUID로. 아니면 빈 값. */
    public static Optional<String> canonical(String value) {
        if (value == null) {
            return Optional.empty();
        }
        String trimmed = value.trim();
        if (DASHED.matcher(trimmed).matches()) {
            return Optional.of(trimmed.toLowerCase(Locale.ROOT));
        }
        if (COMPACT.matcher(trimmed).matches()) {
            return Optional.of(dashed(trimmed));
        }
        return Optional.empty();
    }

    /** 128비트 id → (상위, 하위) long. 색인 테이블이 문자열 없이 id를 들고 있으려고 쓴다. */
    public static long[] toLongs(String canonicalId) {
        UUID uuid = UUID.fromString(canonicalId);
        return new long[]{uuid.getMostSignificantBits(), uuid.getLeastSignificantBits()};
    }

    public static String fromLongs(long high, long low) {
        return new UUID(high, low).toString();
    }

    private static String dashed(String hex) {
        String lower = hex.toLowerCase(Locale.ROOT);
        return lower.substring(0, 8) + "-" + lower.substring(8, 12) + "-" + lower.substring(12, 16)
                + "-" + lower.substring(16, 20) + "-" + lower.substring(20);
    }

    private static String stripExtension(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html") || lower.endsWith(".md") || lower.endsWith(".csv")) {
            return name.substring(0, name.lastIndexOf('.'));
        }
        return name;
    }
}
