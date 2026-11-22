package com.platform.migrationservice.migration.confluence.archive.snapshot;

import com.platform.migrationservice.migration.confluence.dc.ConfluenceContentSummary;

import java.util.List;

/**
 * 발견(intake) 단계가 보는 문서 한 건. ancestors는 루트에서 부모 순서 — DC 발견 결과와 같다.
 */
public record ArchivePageSummary(String id, String type, String title, int version, List<String> ancestors,
                                 String spaceKey, Integer position) {

    public ArchivePageSummary {
        ancestors = List.copyOf(ancestors);
    }

    public String parentId() {
        return ancestors.isEmpty() ? null : ancestors.get(ancestors.size() - 1);
    }

    /** 기존 DC 발견 모델로 — 같은 intake 경로를 탄다. */
    public ConfluenceContentSummary toContentSummary() {
        return new ConfluenceContentSummary(id, title, version, ancestors);
    }
}
