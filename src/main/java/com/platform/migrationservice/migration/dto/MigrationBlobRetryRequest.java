package com.platform.migrationservice.migration.dto;

import jakarta.validation.constraints.Size;

import java.util.List;

/** 데드레터 첨부 재시도 대상 — ids, all, 또는 errorCode(셋 중 하나 이상, 함께 쓰면 교집합). */
public record MigrationBlobRetryRequest(@Size(max = 10000) List<Long> ids, Boolean all,
                                        @Size(max = 128) String errorCode) {
}
