package com.platform.migrationservice.migration.confluence.archive.engine;

/** 아카이브 공급자 엔진 쪽 안정 코드(파서 쪽은 {@code ArchiveCodes}). */
public final class ConfluenceArchiveIssues {

    private ConfluenceArchiveIssues() {
    }

    /** 잡 원본 설정에 아카이브 위치가 없거나 형식이 틀리다. */
    public static final String LOCATION_INVALID = "ARCHIVE_LOCATION_INVALID";
    /** 컨플루언스 아카이브는 zip 하나 또는 디렉터리 하나다(분할 파트는 받지 않는다). */
    public static final String MULTIPART_UNSUPPORTED = "ARCHIVE_MULTIPART_UNSUPPORTED";
    /** 발견 이후 아카이브가 바뀌었다(색인 지문 불일치) — 이 항목은 새 색인 기준으로 옮긴다. */
    public static final String SOURCE_VERSION_DRIFT = "ARCHIVE_SOURCE_VERSION_DRIFT";
    /** 첨부 등록 때 소속 문서 항목을 원장에서 못 찾았다. */
    public static final String BLOB_ORPHANED = "ARCHIVE_BLOB_ORPHANED";
    /** 스페이스 매핑에 없는 스페이스의 문서는 발견하지 않았다(사이트 내보내기). */
    public static final String SPACE_NOT_MAPPED = "ARCHIVE_SPACE_NOT_MAPPED";
    /** attachmentVersions=ALL — 위키 import가 첨부 이전 버전을 받지 않아 현재본만 옮겼다. */
    public static final String ATTACHMENT_HISTORY_UNSUPPORTED = "ARCHIVE_ATTACHMENT_HISTORY_UNSUPPORTED";
}
