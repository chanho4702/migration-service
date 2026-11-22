package com.platform.migrationservice.migration.notion.export.html;

import com.platform.migrationservice.migration.notion.export.NotionExportIndex;

import java.util.Optional;

/**
 * 정본 아카이브 경로 → 노션 페이지 id. 페이지 HTML 안의 상대 링크를 대상 페이지로 바꿀 때 쓴다.
 */
@FunctionalInterface
public interface NotionExportLinkResolver {

    Optional<String> pageIdForPath(String archivePath);

    static NotionExportLinkResolver of(NotionExportIndex index) {
        return path -> index.page(path).map(NotionExportIndex.PageEntry::pageId);
    }

    static NotionExportLinkResolver none() {
        return path -> Optional.empty();
    }
}
