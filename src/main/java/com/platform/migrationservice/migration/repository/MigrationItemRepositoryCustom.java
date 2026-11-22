package com.platform.migrationservice.migration.repository;

import com.platform.migrationservice.migration.model.MigrationItem;
import com.platform.migrationservice.migration.model.MigrationItemStatus;
import com.platform.migrationservice.migration.model.MigrationStage;
import org.springframework.data.domain.Limit;

import java.util.List;

public interface MigrationItemRepositoryCustom {

    /**
     * 키셋 조회(id > after). 주어진 필터만 조건에 넣는다 — {@code (:x is null or …)} 모양은 일반 계획에서
     * 인덱스를 못 탄다(감사 S-18).
     */
    List<MigrationItem> findKeyset(long jobId, long after, MigrationItemStatus status, MigrationStage stage,
                                   String errorCode, Limit limit);
}
