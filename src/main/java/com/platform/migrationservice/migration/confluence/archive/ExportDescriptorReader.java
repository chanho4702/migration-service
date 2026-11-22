package com.platform.migrationservice.migration.confluence.archive;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * `exportDescriptor.properties`를 읽어 내보내기 종류를 판별한다.
 *
 * 판별 규칙(Atlassian 공식 형식 문서가 없어 실물 백업에서 확인된 키로 정한다 — 보고서 §근거):
 * - `exportType`: `space` → 스페이스, `all` → 사이트(공식 값은 이 둘. `site`도 너그럽게 받는다). 그 밖이면 시작 전에 거부한다(R-01 "미지 구조는 차단").
 * - 스페이스 키: `spaceKey`, 새 형식은 `spaceKeys`(쉼표 구분, 여러 스페이스).
 * - 버전: `createdByVersionNumber`(옛 판은 `versionNumber`).
 * - Cloud 백업: `source=cloud`. `source`가 없으면 Cloud 고유 키(`cloudId`·`siteUrl`)를 보조 단서로만 쓴다.
 *   Cloud는 2026-12-01부로 XML 내보내기 지원을 끝내므로(R-11) best-effort다.
 * - `backupAttachments`: 키가 없으면 true(옛 버전은 이 키를 쓰지 않았고 첨부를 늘 담았다).
 *
 * 파일 크기는 64KB로 자른다 — 설명 파일 하나가 힙을 채우지 못하게.
 */
public final class ExportDescriptorReader {

    private static final int MAX_BYTES = 64 * 1024;

    private ExportDescriptorReader() {
    }

    public static ExportDescriptor read(InputStream in) {
        Properties props = new Properties();
        try {
            byte[] bytes = in.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) {
                throw new ArchiveException(ArchiveCodes.DESCRIPTOR_UNSUPPORTED, "descriptor too large");
            }
            // properties는 ISO-8859-1이 표준이지만 \\u 이스케이프만 쓰므로 UTF-8로 읽어도 같다(UTF-8 키 보존)
            props.load(new InputStreamReader(new java.io.ByteArrayInputStream(bytes), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw ArchiveException.io("exportDescriptor.properties", e);
        }
        Map<String, String> raw = new LinkedHashMap<>();
        for (String key : props.stringPropertyNames()) {
            raw.put(key, props.getProperty(key).trim());
        }

        String source = lower(raw.get("source"));
        boolean cloudHints = raw.containsKey("cloudId") || raw.containsKey("siteUrl");
        ExportDescriptor.Origin origin = "cloud".equals(source) || (source == null && cloudHints)
                ? ExportDescriptor.Origin.CLOUD
                : ExportDescriptor.Origin.SERVER;
        if (source != null && !source.equals("cloud") && !source.equals("server")) {
            throw new ArchiveException(ArchiveCodes.DESCRIPTOR_UNSUPPORTED, "source=" + source);
        }

        String type = lower(raw.get("exportType"));
        ExportDescriptor.Scope scope;
        if ("space".equals(type)) {
            scope = ExportDescriptor.Scope.SPACE;
        } else if ("all".equals(type) || "site".equals(type)) {
            scope = ExportDescriptor.Scope.SITE;
        } else {
            throw new ArchiveException(ArchiveCodes.DESCRIPTOR_UNSUPPORTED, "exportType=" + type);
        }
        java.util.List<String> keys = new java.util.ArrayList<>();
        String single = blankToNull(raw.get("spaceKey"));
        if (single != null) {
            keys.add(single);
        }
        String multi = blankToNull(raw.get("spaceKeys"));
        if (multi != null) {
            for (String k : multi.split(",")) {
                if (!k.isBlank() && !keys.contains(k.trim())) {
                    keys.add(k.trim());
                }
            }
        }
        if (scope == ExportDescriptor.Scope.SPACE && keys.isEmpty()) {
            throw new ArchiveException(ArchiveCodes.DESCRIPTOR_UNSUPPORTED, "space export without spaceKey");
        }
        String spaceKey = keys.size() == 1 ? keys.get(0) : null;
        long build = parseLong(raw.getOrDefault("createdByBuildNumber", raw.get("buildNumber")));
        String backup = lower(raw.get("backupAttachments"));
        boolean attachments = backup == null || Boolean.parseBoolean(backup);
        String version = blankToNull(raw.getOrDefault("createdByVersionNumber", raw.get("versionNumber")));
        boolean isSpace = scope == ExportDescriptor.Scope.SPACE;
        return new ExportDescriptor(scope, origin, isSpace ? spaceKey : null,
                isSpace ? java.util.List.copyOf(keys) : java.util.List.of(), version, build, attachments,
                Map.copyOf(raw));
    }

    private static String lower(String v) {
        return v == null || v.isBlank() ? null : v.trim().toLowerCase(Locale.ROOT);
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }

    private static long parseLong(String v) {
        if (v == null || v.isBlank()) {
            return -1;
        }
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
