package com.platform.migrationservice.migration.source;

import com.platform.migrationservice.migration.model.MigrationProvider;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * 아카이브가 어떤 원본인지 판별한다(W0). 중앙 디렉터리 앞쪽 일부만 흘려 읽는다 — 2TB zip이라도 몇 ms다.
 *
 * <ul>
 *   <li><b>컨플루언스 XML 내보내기</b>: {@code entities.xml}(+ {@code exportDescriptor.properties}). 설명 파일에서
 *       buildNumber·exportType(site/space)·source(cloud 여부)를 읽는다. Cloud 백업은 best-effort(R-11)다.</li>
 *   <li><b>노션 내보내기</b>: HTML이면 지원(D-08), Markdown & CSV면 "HTML로 다시 내보내세요"로 막는다.</li>
 *   <li>그 밖은 막는다.</li>
 * </ul>
 * 디렉터리(이미 풀어 둔 백업)는 판별하지 않는다 — 압축을 풀어 두는 것 자체가 2TB를 두 배로 만든다.
 */
@Component
public class MigrationSourceDetector {

    /** 판별에 쓰는 엔트리 상한. 컨플·노션 모두 앞쪽에 표지가 있다. */
    static final long SCAN_LIMIT = 20_000;

    public SourceFingerprint detect(Path path) {
        Map<String, String> details = new LinkedHashMap<>();
        if (Files.isDirectory(path)) {
            return SourceFingerprint.unsupported("DIRECTORY",
                    "압축을 푼 디렉터리는 지원하지 않습니다 — 원본 zip 파일을 그대로 지정하세요", details);
        }
        if (!Files.isRegularFile(path)) {
            return SourceFingerprint.unsupported("MISSING", "원본 파일을 찾을 수 없습니다", details);
        }
        try {
            details.put("sizeBytes", String.valueOf(Files.size(path)));
        } catch (IOException ignored) {
            // 크기는 부가 정보
        }
        ZipCentralDirectory.Entry[] confluence = new ZipCentralDirectory.Entry[2];
        int[] notion = new int[4]; // html, md, csv, indexHtml
        long scanned;
        try {
            scanned = ZipCentralDirectory.scan(path, SCAN_LIMIT, entry -> {
                String name = entry.name();
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.equals("entities.xml") || lower.endsWith("/entities.xml")) {
                    confluence[0] = entry;
                } else if (lower.equals("exportdescriptor.properties") || lower.endsWith("/exportdescriptor.properties")) {
                    confluence[1] = entry;
                } else if (lower.endsWith(".html")) {
                    notion[0]++;
                    if (lower.equals("index.html") || lower.endsWith("/index.html")) {
                        notion[3]++;
                    }
                } else if (lower.endsWith(".md")) {
                    notion[1]++;
                } else if (lower.endsWith(".csv")) {
                    notion[2]++;
                }
                return confluence[0] != null && confluence[1] != null;
            });
        } catch (ZipCentralDirectory.NotAZipException e) {
            return SourceFingerprint.unsupported("NOT_ZIP", "zip 파일이 아니거나 손상됐습니다", details);
        } catch (IOException e) {
            return SourceFingerprint.unsupported("UNREADABLE", "원본 파일을 읽을 수 없습니다", details);
        }
        details.put("scannedEntries", String.valueOf(scanned));
        if (confluence[0] != null) {
            if (confluence[1] != null) {
                readDescriptor(path, confluence[1], details);
            }
            boolean cloud = "cloud".equalsIgnoreCase(details.getOrDefault("source", ""))
                    || details.containsKey("cloudId");
            details.put("cloud", String.valueOf(cloud));
            return new SourceFingerprint(MigrationProvider.CONFLUENCE_ARCHIVE, "CONFLUENCE_XML_EXPORT", true, null,
                    details);
        }
        if (notion[0] > 0 && notion[0] >= notion[1]) {
            details.put("htmlEntries", String.valueOf(notion[0]));
            details.put("indexHtml", String.valueOf(notion[3] > 0));
            return new SourceFingerprint(MigrationProvider.NOTION_EXPORT, "NOTION_HTML_EXPORT", true, null, details);
        }
        if (notion[1] > 0 || notion[2] > 0) {
            return new SourceFingerprint(MigrationProvider.NOTION_EXPORT, "NOTION_MARKDOWN_EXPORT", false,
                    "지원하지 않는 내보내기 포맷입니다(HTML로 다시 내보내세요)", details);
        }
        return SourceFingerprint.unsupported("UNKNOWN",
                "알 수 없는 원본입니다 — 컨플루언스 XML 백업 또는 노션 HTML 내보내기 zip만 지원합니다", details);
    }

    private static void readDescriptor(Path zip, ZipCentralDirectory.Entry entry, Map<String, String> details) {
        try {
            byte[] bytes = ZipCentralDirectory.read(zip, entry, 64 * 1024);
            Properties properties = new Properties();
            properties.load(new StringReader(new String(bytes, StandardCharsets.UTF_8)));
            for (String key : new String[]{"buildNumber", "createdByBuildNumber", "exportType", "spaceKey",
                    "source", "backupAttachments", "versionNumber", "cloudId", "supportEntitlementNumber"}) {
                String value = properties.getProperty(key);
                if (value != null) {
                    details.put(key, value.length() <= 200 ? value : value.substring(0, 200));
                }
            }
        } catch (IOException | IllegalArgumentException e) {
            details.put("descriptorError", "unreadable");
        }
    }
}
