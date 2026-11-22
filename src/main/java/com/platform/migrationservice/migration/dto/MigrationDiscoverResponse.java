package com.platform.migrationservice.migration.dto;

/**
 * discovered = 원본에서 본 페이지 수, enqueued = 새로 담은 수, skipped = 이미 담겨 있어 건너뛴 수.
 *
 * <p>W1부터 관리 API의 발견은 비동기다(202). 그때 세 수는 "지금까지 원장에 담긴 수"이고 state가
 * RUNNING이다 — 진행은 {@code GET /{id}/status}의 discovery로 본다. 동기 발견(도구·테스트)은 이번 실행의
 * 집계와 DONE을 준다.
 */
public record MigrationDiscoverResponse(int discovered, int enqueued, int skipped, String state) {

    public MigrationDiscoverResponse(int discovered, int enqueued, int skipped) {
        this(discovered, enqueued, skipped, "DONE");
    }
}
