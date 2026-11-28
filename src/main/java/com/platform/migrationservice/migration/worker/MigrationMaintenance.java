package com.platform.migrationservice.migration.worker;

import com.platform.migrationservice.migration.MigrationPayloadStore;
import com.platform.migrationservice.migration.discovery.MigrationDiscoveryRunner;
import com.platform.migrationservice.migration.ledger.LeaseHeartbeat;
import com.platform.migrationservice.migration.ledger.MigrationProgressSampler;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.staging.StagingVolume;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 정비 루프 — 워커 풀과 따로 돈다(워커가 바빠도 lease·마감이 밀리지 않게).
 * <ul>
 *   <li>lease/3: 하트비트(점유 연장) + 노드 하트비트(migration_node — 속도 예산을 노드 수로 나눈다)</li>
 *   <li>5초: 만료 lease 회수, 다 끝난 잡 마감(집계 기반), 만료된 발견 넘겨받기</li>
 *   <li>1분: 진행 스냅샷(처리율·ETA)</li>
 *   <li>10분: 산출물 보존 기한이 지난 잡 정리, 죽은 노드 행 정리, 스테이징 사용량 재계산</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "platform.migration.worker.enabled", havingValue = "true", matchIfMissing = true)
@Slf4j
public class MigrationMaintenance implements SmartLifecycle {

    private final MigrationWorkerService service;
    private final MigrationFinalizer finalizer;
    private final com.platform.migrationservice.migration.blob.BlobSpoolSweeper spoolSweeper;
    private final LeaseHeartbeat heartbeat;
    private final MigrationDiscoveryRunner discovery;
    private final MigrationProgressSampler progress;
    private final MigrationPayloadStore payloads;
    private final MigrationJobRepository jobs;
    private final MigrationWorkerProperties properties;
    private final JdbcTemplate jdbc;
    private final StagingVolume staging;
    private final MigrationMetrics metrics;
    private final com.platform.migrationservice.migration.verify.MigrationReconciliationService reconciliation;
    private ScheduledExecutorService scheduler;
    private volatile boolean running;
    private final Instant startedAt = Instant.now();

    public MigrationMaintenance(MigrationWorkerService service, LeaseHeartbeat heartbeat,
                                MigrationDiscoveryRunner discovery, MigrationProgressSampler progress,
                                MigrationPayloadStore payloads, MigrationJobRepository jobs,
                                MigrationWorkerProperties properties, JdbcTemplate jdbc, StagingVolume staging,
                                MigrationMetrics metrics,
                                com.platform.migrationservice.migration.verify.MigrationReconciliationService reconciliation,
                                MigrationFinalizer finalizer,
                                com.platform.migrationservice.migration.blob.BlobSpoolSweeper spoolSweeper) {
        this.finalizer = finalizer;
        this.spoolSweeper = spoolSweeper;
        this.service = service;
        this.heartbeat = heartbeat;
        this.discovery = discovery;
        this.progress = progress;
        this.payloads = payloads;
        this.jobs = jobs;
        this.properties = properties;
        this.jdbc = jdbc;
        this.staging = staging;
        this.metrics = metrics;
        this.reconciliation = reconciliation;
    }

    @Override
    public void start() {
        scheduler = Executors.newScheduledThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "migration-maintenance");
            thread.setDaemon(true);
            return thread;
        });
        long beat = Math.max(1000, properties.heartbeatInterval().toMillis());
        scheduler.scheduleWithFixedDelay(guard("heartbeat", this::beat), 0, beat, TimeUnit.MILLISECONDS);
        scheduler.scheduleWithFixedDelay(guard("sweep", this::sweep), 5, 5, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(guard("progress", () -> progress.sampleRunning(Instant.now())),
                60, 60, TimeUnit.SECONDS);
        // 기동 직후 한 번(죽은 쓰기의 .part·끝난 잡의 스풀 정리) — 그 뒤 10분마다.
        scheduler.scheduleWithFixedDelay(guard("housekeeping", this::housekeeping), 5, 600, TimeUnit.SECONDS);
        running = true;
    }

    @Override
    public void stop() {
        running = false;
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        jdbc.update("DELETE FROM migration_node WHERE worker_id = ?", properties.workerId());
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @PreDestroy
    void shutdown() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    void beat() {
        Instant now = Instant.now();
        heartbeat.beat(now.plus(properties.lease()));
        jdbc.update("""
                INSERT INTO migration_node (worker_id, started_at, heartbeat_at) VALUES (?, ?, ?)
                ON CONFLICT (worker_id) DO UPDATE SET heartbeat_at = EXCLUDED.heartbeat_at
                """, properties.workerId(), Timestamp.from(startedAt), Timestamp.from(now));
    }

    void sweep() {
        Instant now = Instant.now();
        service.reclaimExpiredLeases(now);
        for (MigrationJob job : jobs.findByStatusOrderByCreatedAtAscIdAsc(MigrationJobStatus.RUNNING)) {
            service.finalizeJobIfDrained(job.getId(), now);
        }
        // 내구성 마감(64 #2) — 준비 시각이 지났고 lease가 없거나 만료된 마무리 단계를 집는다(다른 노드 크래시 회수 포함).
        finalizer.sweep(now);
        discovery.resumeExpired(now);
        reconciliation.reclaimStale(now);
    }

    void housekeeping() {
        Instant now = Instant.now();
        List<Long> expired = jdbc.queryForList(
                "SELECT id FROM migration_job WHERE payload_purge_after IS NOT NULL AND payload_purge_after <= ?",
                Long.class, Timestamp.from(now));
        for (Long jobId : expired) {
            int rows = payloads.purgeJob(jobId);
            jdbc.update("UPDATE migration_job SET payload_purge_after = NULL, lock_version = lock_version + 1 WHERE id = ?",
                    jobId);
            log.info("보존 기한이 지난 이관 산출물을 지웠다: job={} rows={}", jobId, rows);
        }
        jdbc.update("DELETE FROM migration_node WHERE heartbeat_at < ?", Timestamp.from(now.minus(Duration.ofHours(1))));
        jdbc.update("DELETE FROM migration_job_progress WHERE sampled_at < ?", Timestamp.from(now.minus(Duration.ofDays(2))));
        // 샤드 카운터(V10 트리거)만 더한다 — 산출물 행 전체 sum은 300만 문서 잡에서 10분마다 풀스캔이었다(Codex 64 #8)
        jdbc.update("""
                DELETE FROM migration_payload_usage u
                 WHERE NOT EXISTS (SELECT 1 FROM migration_job j WHERE j.id = u.job_id)
                """);
        Long payloadBytes = jdbc.queryForObject(
                "SELECT COALESCE(sum(bytes), 0) FROM migration_payload_usage", Long.class);
        long bytes = payloadBytes == null ? 0 : payloadBytes;
        // 첨부 스풀도 같은 볼륨이다(64 #6) — 끝난·실패한 첨부와 죽은 쓰기의 잔해를 지우고 남은 스풀을 합산한다.
        long spoolBytes = spoolSweeper.sweep(now).remainingBytes();
        staging.resetTracked(bytes + spoolBytes);
        metrics.payloadBytes(bytes);
        metrics.stagingBytes(staging.trackedBytes());
    }

    private Runnable guard(String name, Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                log.error("이관 정비 작업 실패: {}", name, e);
            }
        };
    }
}
