package com.platform.migrationservice.migration.model;

/**
 * 워커 풀 구분. 원본 JSON·정규화(META), 바이트 전송(BYTES), 위키 쓰기·검증(WRITE)을 서로 다른
 * bounded 풀이 집는다 — 느린 대형 첨부가 메타 처리를 굶기지 않고, 위키 쓰기 동시성을 따로 묶는다.
 * 원장 claim 인덱스의 앞 열이다.
 */
public enum MigrationLane {
    META,
    BYTES,
    WRITE;

    public static MigrationLane of(MigrationStage stage) {
        return switch (stage) {
            case EXTRACT, NORMALIZE -> META;
            case MEDIA_COPY -> BYTES;
            case RESOLVE, VERIFY, DONE -> WRITE;
        };
    }
}
