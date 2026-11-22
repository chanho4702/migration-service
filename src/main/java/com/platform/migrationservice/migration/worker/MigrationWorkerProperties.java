package com.platform.migrationservice.migration.worker;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * worker 실행 파라미터(10_planner_spec §A-4). lease는 하트비트가 lease/3마다 연장하므로 "처리 시간
 * 상한"이 아니라 "노드가 죽었을 때 회수까지 걸리는 시간"이다.
 */
@Component
public record MigrationWorkerProperties(
        @Value("${platform.migration.worker.worker-id:}") String workerId,
        @Value("${platform.migration.worker.lease:PT2M}") Duration lease,
        @Value("${platform.migration.worker.retry-backoff:PT30S}") Duration retryBackoff,
        @Value("${platform.migration.worker.retry-backoff-max:PT30M}") Duration retryBackoffMax,
        @Value("${platform.migration.worker.max-attempts:8}") int maxAttempts,
        @Value("${platform.migration.worker.batch-size:25}") int batchSize,
        @Value("${platform.migration.worker.meta-threads:16}") int metaThreads,
        @Value("${platform.migration.worker.bytes-threads:8}") int bytesThreads,
        @Value("${platform.migration.worker.write-threads:8}") int writeThreads,
        @Value("${platform.migration.worker.claim-batch:4}") int claimBatch,
        @Value("${platform.migration.worker.idle-sleep:PT2S}") Duration idleSleep,
        @Value("${platform.migration.worker.max-parent-wait:PT24H}") Duration maxParentWait,
        @Value("${platform.migration.worker.throttle-default-wait:PT30S}") Duration throttleDefaultWait,
        @Value("${platform.migration.worker.write-backlog-limit:2000}") long writeBacklogLimit) {

    public MigrationWorkerProperties {
        workerId = workerId == null || workerId.isBlank() ? defaultWorkerId() : workerId;
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be at least 1");
        }
        if (batchSize < 1 || claimBatch < 1) {
            throw new IllegalArgumentException("batchSize/claimBatch must be at least 1");
        }
        if (lease.isZero() || lease.isNegative()) {
            throw new IllegalArgumentException("lease must be positive");
        }
        if (metaThreads < 0 || bytesThreads < 0 || writeThreads < 0) {
            throw new IllegalArgumentException("thread counts must not be negative");
        }
    }

    /** 하트비트 주기 = lease/3. 두 번 연속 놓쳐도 lease가 남는다. */
    public Duration heartbeatInterval() {
        return lease.dividedBy(3);
    }

    public int threadsFor(com.platform.migrationservice.migration.model.MigrationLane lane) {
        return switch (lane) {
            case META -> metaThreads;
            case BYTES -> bytesThreads;
            case WRITE -> writeThreads;
        };
    }

    private static String defaultWorkerId() {
        String host = System.getenv("HOSTNAME");
        String base = host == null || host.isBlank() ? "migration-service" : host;
        String id = base + "-" + Long.toHexString(ProcessHandle.current().pid());
        return id.length() <= 64 ? id : id.substring(id.length() - 64);
    }
}
