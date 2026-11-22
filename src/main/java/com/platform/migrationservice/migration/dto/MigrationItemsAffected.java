package com.platform.migrationservice.migration.dto;

/** 일괄 조작 결과. jobStatus는 조작 뒤 잡 상태(재시도면 RUNNING으로 다시 열린다). */
public record MigrationItemsAffected(long affected, String jobStatus) {
}
