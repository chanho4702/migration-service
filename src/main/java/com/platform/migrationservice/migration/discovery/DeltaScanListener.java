package com.platform.migrationservice.migration.discovery;

import java.time.Instant;

/** 델타 실행의 원본 목록 전체 순회가 끝났다(W6 삭제 감지 훅). */
public interface DeltaScanListener {

    void scanned(long jobId, long runId, Instant now, long touched);
}
