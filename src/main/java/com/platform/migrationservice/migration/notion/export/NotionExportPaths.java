package com.platform.migrationservice.migration.notion.export;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Optional;

import static com.platform.migrationservice.migration.notion.export.NotionExportErrorCode.ARCHIVE_UNSAFE_PATH;

/**
 * 아카이브 경로의 정본 형태: 슬래시 구분, 앞 슬래시 없음, `.`·빈 세그먼트 없음, NFC.
 *
 * <p>엔트리 이름이든 페이지 HTML의 상대 링크든 이 형태로 맞춘 뒤에야 서로 비교한다(Codex: "상대 링크를
 * canonical archive path로 해석한 뒤 URL decode와 Unicode normalization"). macOS에서 만든 zip은 한글
 * 파일명이 NFD라, 정규화 없이 비교하면 같은 파일을 못 찾는다.</p>
 *
 * <p>바이트를 디스크에 풀지 않으니 `..`가 파일 시스템을 탈출하지는 않지만, 엔트리 이름에 `..`가
 * 있다는 것은 정상 노션 내보내기가 아니라는 뜻이라 아카이브째 거부한다. 링크의 `..`는 정상이다
 * (형제 페이지로 가는 링크) — 루트 위로 올라가는 링크만 버린다.</p>
 */
public final class NotionExportPaths {

    private NotionExportPaths() {
    }

    /** 엔트리 이름 → 정본 경로. 루트 밖·절대경로·NUL이면 {@link NotionExportException}. */
    public static String normalizeEntryName(String raw) {
        if (raw == null || raw.isEmpty() || raw.indexOf('\0') >= 0) {
            throw new NotionExportException(ARCHIVE_UNSAFE_PATH, "empty or NUL entry name");
        }
        String value = raw.replace('\\', '/');
        if (value.startsWith("/") || (value.length() > 1 && value.charAt(1) == ':')) {
            throw new NotionExportException(ARCHIVE_UNSAFE_PATH, "absolute entry name");
        }
        StringBuilder out = new StringBuilder(value.length());
        for (String segment : value.split("/")) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                throw new NotionExportException(ARCHIVE_UNSAFE_PATH, "parent segment in entry name");
            }
            if (!out.isEmpty()) {
                out.append('/');
            }
            out.append(segment);
        }
        if (out.isEmpty()) {
            throw new NotionExportException(ARCHIVE_UNSAFE_PATH, "empty entry name");
        }
        return Normalizer.normalize(out, Normalizer.Form.NFC);
    }

    /**
     * 페이지 {@code fromPath} 안의 상대 링크 → 정본 경로. 외부 URL·앵커만 있는 링크·루트 밖 링크는 비어 있다.
     * 쿼리·프래그먼트는 뗀다.
     */
    public static Optional<String> resolveRelative(String fromPath, String href) {
        if (href == null || href.isBlank()) {
            return Optional.empty();
        }
        String value = href.trim();
        if (value.startsWith("#") || value.startsWith("/") || value.startsWith("//")) {
            return Optional.empty();
        }
        if (hasScheme(value)) {
            return Optional.empty();
        }
        int cut = indexOfAny(value, '#', '?');
        if (cut >= 0) {
            value = value.substring(0, cut);
        }
        String decoded = URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8).replace('\\', '/');
        Deque<String> stack = new ArrayDeque<>();
        int slash = fromPath.lastIndexOf('/');
        if (slash > 0) {
            for (String segment : fromPath.substring(0, slash).split("/")) {
                stack.addLast(segment);
            }
        }
        for (String segment : decoded.split("/")) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (stack.isEmpty()) {
                    return Optional.empty();
                }
                stack.removeLast();
                continue;
            }
            stack.addLast(segment);
        }
        if (stack.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(Normalizer.normalize(String.join("/", stack), Normalizer.Form.NFC));
    }

    /** 경로의 디렉터리 부분(없으면 빈 문자열). */
    public static String parent(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }

    /** 마지막 세그먼트. */
    public static String fileName(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }

    public static String extension(String path) {
        String name = fileName(path);
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public static boolean isExternal(String href) {
        return href != null && hasScheme(href.trim());
    }

    private static boolean hasScheme(String value) {
        try {
            URI uri = new URI(value.replace(" ", "%20"));
            return uri.getScheme() != null && uri.getScheme().length() > 1;
        } catch (URISyntaxException exception) {
            int colon = value.indexOf(':');
            int slash = value.indexOf('/');
            return colon > 1 && (slash < 0 || colon < slash);
        }
    }

    private static int indexOfAny(String value, char first, char second) {
        int a = value.indexOf(first);
        int b = value.indexOf(second);
        if (a < 0) {
            return b;
        }
        if (b < 0) {
            return a;
        }
        return Math.min(a, b);
    }
}
