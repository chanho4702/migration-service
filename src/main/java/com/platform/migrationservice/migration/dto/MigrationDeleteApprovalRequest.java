package com.platform.migrationservice.migration.dto;

import jakarta.validation.constraints.Size;

import java.util.List;

/** 삭제 후보 승인. ids 또는 all. 후보가 가드(문서 2%·1,000건)를 넘으면 confirmLargeDelete가 있어야 한다. */
public record MigrationDeleteApprovalRequest(@Size(max = 10000) List<Long> ids, Boolean all,
                                             Boolean confirmLargeDelete) {
}
