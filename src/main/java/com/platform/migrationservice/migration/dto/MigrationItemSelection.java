package com.platform.migrationservice.migration.dto;

import com.platform.migrationservice.migration.model.MigrationItemStatus;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 항목 일괄 조작(재시도·건너뛰기)의 대상. ids나 filter 중 하나. reason은 건너뛰기에서 필수(보고서에 남는다).
 *
 * @param ids    항목 id(≤1,000)
 * @param filter 오류 코드·상태로 고르기(재시도는 DEAD_LETTER만 대상)
 */
public record MigrationItemSelection(@Size(max = 1000) List<Long> ids, Filter filter, @Size(max = 500) String reason) {

    public record Filter(@Size(max = 128) String code, MigrationItemStatus status) {
    }
}
