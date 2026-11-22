package com.platform.migrationservice.migration.source;

import com.platform.migrationservice.migration.model.MigrationProvider;

import java.util.Map;

/**
 * 원본 판별 결과(W0 "지원 원본 판별기"). 모르는 원본은 일부만 옮기지 않고 시작 전에 막는다.
 *
 * @param provider  판별된 공급자(모르면 null)
 * @param format    포맷 이름(CONFLUENCE_XML_EXPORT, NOTION_HTML_EXPORT, NOTION_MARKDOWN_EXPORT, UNKNOWN …)
 * @param supported 이 엔진이 옮길 수 있는가
 * @param reason    지원하지 않는 이유(한국어, 화면에 그대로) — supported면 null
 * @param details   버전 지문(buildNumber, exportType, cloud 여부 등)
 */
public record SourceFingerprint(MigrationProvider provider, String format, boolean supported, String reason,
                                Map<String, String> details) {

    public static SourceFingerprint unsupported(String format, String reason, Map<String, String> details) {
        return new SourceFingerprint(null, format, false, reason, details);
    }
}
