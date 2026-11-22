package com.platform.migrationservice.migration;

import com.platform.migrationservice.migration.model.MigrationPayload;
import com.platform.migrationservice.migration.model.MigrationProvider;

/**
 * 위키 멱등 키(`X-Import-Key`·`importKey`, E-2.0) 만들기 — 문서·첨부·댓글 공통.
 *
 * <p>모양: {@code <원본 계열>:<원본 인스턴스>:<원본 id>}. 계열은 원본 시스템 단위다 — 컨플 REST와 컨플 XML
 * 백업은 같은 원본의 다른 경로이므로 둘 다 {@code confluence-dc}, 노션 API와 노션 내보내기는 둘 다
 * {@code notion}. 그래야 아카이브 1차 이관 뒤 REST·API 델타가 위키에서 같은 문서를 가리킨다(위키는
 * 같은 키 재요청에 기존 문서를 돌려준다). 위키 상한 200자를 넘으면 앞부분 + sha256으로 줄인다.
 */
public final class ImportKeys {

    private static final int MAX = 200;

    private ImportKeys() {
    }

    public static String family(MigrationProvider provider) {
        return switch (provider) {
            case CONFLUENCE_DC, CONFLUENCE_ARCHIVE -> "confluence-dc";
            case NOTION, NOTION_EXPORT -> "notion";
        };
    }

    public static String page(MigrationProvider provider, String instance, String externalObjectId) {
        return clamp(family(provider) + ":" + instance + ":" + externalObjectId);
    }

    public static String comment(MigrationProvider provider, String instance, String sourceCommentId) {
        return clamp(family(provider) + ":" + instance + ":c-" + sourceCommentId);
    }

    public static String attachment(MigrationProvider provider, String instance, String blobKey) {
        return clamp(family(provider) + ":" + instance + ":att:" + blobKey);
    }

    static String clamp(String raw) {
        if (raw.length() <= MAX) {
            return raw;
        }
        return raw.substring(0, 120) + "~" + MigrationPayload.sha256(raw);
    }
}
