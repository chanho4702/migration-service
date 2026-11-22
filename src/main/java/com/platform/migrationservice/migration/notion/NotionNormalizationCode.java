package com.platform.migrationservice.migration.notion;

public enum NotionNormalizationCode {
    INVALID_SNAPSHOT,
    UNSUPPORTED_SNAPSHOT_VERSION,
    UNSUPPORTED_NOTION_API_VERSION,
    INCOMPLETE_PAGINATION,
    MISSING_BLOCK_CHILDREN,
    PAGE_TITLE_MISSING,
    /** 내보내기 HTML이 한도를 넘거나 노션 페이지 구조(article/page-body)가 아니다. */
    INVALID_EXPORT_HTML
}
