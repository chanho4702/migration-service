package com.platform.migrationservice.migration.dto;

import java.util.List;

/**
 * 항목 표의 한 묶음. 키셋(`after`)으로 부르면 page는 -1이고 nextAfter로 이어 부른다(오프셋·count(*) 없음,
 * 감사 S-18). total은 집계 테이블에서 읽은 값이고, 오류 코드 필터가 있으면 -1(모름)이다.
 */
public record MigrationItemPageResponse(List<MigrationItemResponse> items, int page, int size, long total,
                                        Long nextAfter) {

    public MigrationItemPageResponse(List<MigrationItemResponse> items, int page, int size, long total) {
        this(items, page, size, total, null);
    }
}
