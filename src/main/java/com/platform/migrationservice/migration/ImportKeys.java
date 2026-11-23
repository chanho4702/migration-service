package com.platform.migrationservice.migration;

import com.platform.migrationservice.migration.model.MigrationPayload;
import com.platform.migrationservice.migration.model.MigrationProvider;

/**
 * 위키 멱등 키(`X-Import-Key`·`importKey`, E-2.0) 만들기 — 문서·첨부·댓글 공통.
 *
 * <p>모양: {@code <원본 계열>:<원본 인스턴스>:<원본 id>}. 계열은 원본 시스템 단위다 — 컨플 REST와 컨플 XML
 * 백업은 같은 원본의 다른 경로이므로 둘 다 {@code confluence-dc}, 노션 API와 노션 내보내기는 둘 다
 * {@code notion}. 그래야 아카이브 1차 이관 뒤 REST·API 델타가 위키에서 같은 문서를 가리킨다(위키는
 * 같은 키 재요청에 기존 문서를 돌려준다).
 *
 * <p>키는 HTTP 헤더({@code X-Import-Key})로도 가므로 <b>출력 가능한 ASCII(0x21~0x7E)만, 최대 200자</b>(E-2.0).
 * 원본 id 부분에 그 밖의 문자(한글 파일명·공백 등)가 있거나 200자를 넘으면 원본 id 부분을
 * {@code h-<sha256(원문 전체)>}로 접는다 — {@code <계열>:<인스턴스>:<종류>:h-…}. 접두가 남으므로 대조의 계열 판정
 * ({@code family:instance:})은 그대로 동작하고, 같은 원문은 언제나 같은 키가 된다.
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
        return fold(family(provider) + ":" + instance + ":", externalObjectId);
    }

    public static String comment(MigrationProvider provider, String instance, String sourceCommentId) {
        return fold(family(provider) + ":" + instance + ":c-", sourceCommentId);
    }

    public static String attachment(MigrationProvider provider, String instance, String blobKey) {
        return fold(family(provider) + ":" + instance + ":att:", blobKey);
    }

    /** 헤더에 그대로 실을 수 있는 키인가(출력 가능한 ASCII, 1~200자). */
    public static boolean valid(String key) {
        return key != null && !key.isEmpty() && key.length() <= MAX && printableAscii(key);
    }

    static String fold(String prefix, String id) {
        String raw = prefix + id;
        if (valid(raw)) {
            return raw;
        }
        String hashed = "h-" + MigrationPayload.sha256(raw);
        // 접두(계열·인스턴스)가 이미 규칙을 어기면(비ASCII 인스턴스 등) 접두까지 접는다 — 키는 언제나 유효해야 한다.
        if (printableAscii(prefix) && prefix.length() + hashed.length() <= MAX) {
            return prefix + hashed;
        }
        return hashed;
    }

    private static boolean printableAscii(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }
}
