package com.platform.migrationservice.migration.confluence.archive;

/**
 * 아카이브 경로의 안정 코드. 이슈 원장(`migration_job_issue.code`)과 관리 화면이 이 문자열로 갈라
 * 보므로 바꾸지 않는다 — 새 실패가 생기면 코드를 추가한다.
 */
public final class ArchiveCodes {

    private ArchiveCodes() {
    }

    // ── 소스 ──
    public static final String SOURCE_OUTSIDE_ROOT = "ARCHIVE_SOURCE_OUTSIDE_ROOT";
    public static final String SOURCE_NOT_FOUND = "ARCHIVE_SOURCE_NOT_FOUND";
    public static final String SOURCE_UNSUPPORTED = "ARCHIVE_SOURCE_UNSUPPORTED";
    public static final String IO_FAILED = "ARCHIVE_IO_FAILED";
    /** 읽는 도중 원본 객체가 바뀌었다(S3 If-Match 412) — 섞인 블록으로 읽지 않는다. 새 원본으로 잡을 다시 만든다. */
    public static final String SOURCE_CHANGED = "ARCHIVE_SOURCE_CHANGED";

    // ── zip 구조·보안 ──
    public static final String ZIP_CORRUPT = "ARCHIVE_ZIP_CORRUPT";
    public static final String ZIP_TOO_MANY_ENTRIES = "ARCHIVE_ZIP_TOO_MANY_ENTRIES";
    public static final String ENTRY_NAME_REJECTED = "ARCHIVE_ENTRY_NAME_REJECTED";
    public static final String ENTRY_ENCRYPTED = "ARCHIVE_ENTRY_ENCRYPTED";
    public static final String ENTRY_METHOD_UNSUPPORTED = "ARCHIVE_ENTRY_METHOD_UNSUPPORTED";
    public static final String ENTRY_BOMB = "ARCHIVE_ENTRY_BOMB";
    public static final String ENTRY_TOO_LARGE = "ARCHIVE_ENTRY_TOO_LARGE";
    public static final String ENTRY_CRC_MISMATCH = "ARCHIVE_ENTRY_CRC_MISMATCH";
    public static final String ENTRY_DUPLICATE = "ARCHIVE_ENTRY_DUPLICATE";
    public static final String NAME_ENCODING = "ARCHIVE_NAME_ENCODING";
    public static final String TOTAL_SIZE_EXCEEDED = "ARCHIVE_TOTAL_SIZE_EXCEEDED";

    // ── 내보내기 형식 ──
    public static final String DESCRIPTOR_MISSING = "ARCHIVE_DESCRIPTOR_MISSING";
    public static final String DESCRIPTOR_UNSUPPORTED = "ARCHIVE_DESCRIPTOR_UNSUPPORTED";
    public static final String ENTITIES_MISSING = "ARCHIVE_ENTITIES_MISSING";
    public static final String XML_DOCTYPE_REJECTED = "ARCHIVE_XML_DOCTYPE_REJECTED";
    public static final String XML_MALFORMED = "ARCHIVE_XML_MALFORMED";
    public static final String XML_VALUE_TOO_LARGE = "ARCHIVE_XML_VALUE_TOO_LARGE";
    public static final String UNKNOWN_CLASS = "ARCHIVE_UNKNOWN_CLASS";
    public static final String INDEX_INCOMPLETE = "ARCHIVE_INDEX_INCOMPLETE";

    // ── 조립 ──
    public static final String PAGE_NOT_FOUND = "ARCHIVE_PAGE_NOT_FOUND";
    public static final String BODY_MISSING = "ARCHIVE_BODY_MISSING";
    public static final String BODY_NOT_STORAGE = "ARCHIVE_BODY_NOT_STORAGE";
    public static final String SPACE_MISSING = "ARCHIVE_SPACE_MISSING";
    public static final String USER_UNRESOLVED = "ARCHIVE_USER_UNRESOLVED";
    public static final String PARENT_CYCLE = "ARCHIVE_PARENT_CYCLE";
    public static final String HISTORY_LIMITED = "ARCHIVE_HISTORY_LIMITED";

    // ── 첨부 ──
    public static final String ATTACHMENT_ENTRY_MISSING = "ARCHIVE_ATTACHMENT_ENTRY_MISSING";
    public static final String ATTACHMENT_EMPTY = "ARCHIVE_ATTACHMENT_EMPTY";
    public static final String ATTACHMENT_SIZE_MISMATCH = "ARCHIVE_ATTACHMENT_SIZE_MISMATCH";
    public static final String ATTACHMENTS_NOT_EXPORTED = "ARCHIVE_ATTACHMENTS_NOT_EXPORTED";
}
