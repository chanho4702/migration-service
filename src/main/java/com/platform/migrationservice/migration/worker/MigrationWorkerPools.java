package com.platform.migrationservice.migration.worker;

import com.platform.migrationservice.migration.ledger.MigrationCounters;
import com.platform.migrationservice.migration.model.MigrationItemStatus;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.model.MigrationLane;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.staging.StagingVolume;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 풀 3개(META·BYTES·WRITE)의 연속 루프(감사 S-27·S-28, 10_planner_spec §C-3).
 *
 * <p>스레드마다: RUNNING 잡을 라운드로빈으로 돌며 자기 풀(lane)의 항목을 작은 배치(기본 4)로 claim해 처리한다.
 * 모든 잡에서 하나도 못 집으면 그때만 잠깐(기본 2초) 쉰다 — 예전의 "10초마다 25단계"가 아니다.
 *
 * <p>backpressure:
 * <ul>
 *   <li>원본 예산 — 공급자 클라이언트의 {@code SourceRateLimiter}(THROTTLED면 항목이 미뤄지고 스레드는 다음 일).</li>
 *   <li>위키 쓰기 — WRITE 풀 크기가 동시성 상한, 위키 429는 THROTTLED.</li>
 *   <li>로컬 — 스테이징 상한·디스크 90%면 BYTES 풀이 claim을 멈추고, WRITE 대기열이 상한을 넘으면 META 풀이
 *       앞서 달리지 않는다(페이로드가 디스크에 쌓이지 않게).</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "platform.migration.worker.enabled", havingValue = "true", matchIfMissing = true)
@Slf4j
public class MigrationWorkerPools implements SmartLifecycle {

    private static final long JOB_CACHE_NANOS = 2_000_000_000L;

    private final MigrationWorker worker;
    private final MigrationWorkerService service;
    private final MigrationJobRepository jobs;
    private final MigrationCounters counters;
    private final MigrationWorkerProperties properties;
    private final MigrationMetrics metrics;
    private final StagingVolume staging;
    private final com.platform.migrationservice.migration.ledger.LeaseHeartbeat heartbeat;

    private final AtomicBoolean running = new AtomicBoolean();
    private final List<Thread> threads = new ArrayList<>();
    private volatile List<MigrationJob> cachedJobs = List.of();
    private volatile long cachedAt;
    private final Map<Long, long[]> backlogCache = new ConcurrentHashMap<>();

    public MigrationWorkerPools(MigrationWorker worker, MigrationWorkerService service, MigrationJobRepository jobs,
                                MigrationCounters counters, MigrationWorkerProperties properties,
                                MigrationMetrics metrics, StagingVolume staging,
                                com.platform.migrationservice.migration.ledger.LeaseHeartbeat heartbeat) {
        this.heartbeat = heartbeat;
        this.worker = worker;
        this.service = service;
        this.jobs = jobs;
        this.counters = counters;
        this.properties = properties;
        this.metrics = metrics;
        this.staging = staging;
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        for (MigrationLane lane : MigrationLane.values()) {
            for (int i = 0; i < properties.threadsFor(lane); i++) {
                int index = i;
                Thread thread = new Thread(() -> loop(lane, index), "migration-" + lane.name().toLowerCase() + "-" + i);
                thread.setDaemon(true);
                threads.add(thread);
                thread.start();
            }
        }
        log.info("이관 워커 풀 시작: META={} BYTES={} WRITE={}", properties.metaThreads(), properties.bytesThreads(),
                properties.writeThreads());
    }

    @Override
    public void stop() {
        running.set(false);
        threads.forEach(Thread::interrupt);
        threads.clear();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    private void loop(MigrationLane lane, int index) {
        AtomicInteger inflight = metrics.inflight(lane);
        int cursor = index;
        while (running.get()) {
            boolean didWork = false;
            try {
                List<MigrationJob> runnable = runningJobs();
                for (int n = 0; n < runnable.size() && running.get(); n++) {
                    MigrationJob job = runnable.get(Math.floorMod(cursor++, runnable.size()));
                    if (!mayClaim(lane, job)) {
                        continue;
                    }
                    List<MigrationStageWork> batch = service.claimBatch(job, lane, properties.claimBatch(), Instant.now());
                    if (batch.isEmpty()) {
                        continue;
                    }
                    didWork = true;
                    // 배치 전체를 곧바로 하트비트에 올린다(64 #4) — 뒤쪽 항목이 차례를 기다리는 동안 lease가 끝나
                    // 다른 노드가 회수하고 이 노드가 늦게 같은 일을 하는 중복을 막는다.
                    List<com.platform.migrationservice.migration.ledger.LeaseHeartbeat.Lease> queued = new java.util.ArrayList<>();
                    for (MigrationStageWork work : batch) {
                        queued.add(heartbeat.holdQueued("migration_item", work.jobId(), work.itemId(), work.claimToken()));
                    }
                    try {
                        for (int i = 0; i < batch.size(); i++) {
                            MigrationStageWork work = batch.get(i);
                            var wait = queued.get(i);
                            boolean lost = wait.isLost();
                            wait.close(); // 처리 중 점유는 worker.process가 다시 잡는다(그때는 스레드를 깨우는 점유)
                            if (lost) {
                                log.warn("차례를 기다리던 항목의 점유를 잃었다 — 건너뛴다: job={} item={}",
                                        work.jobId(), work.itemId());
                                continue;
                            }
                            inflight.incrementAndGet();
                            try {
                                worker.process(work, Instant::now);
                            } finally {
                                inflight.decrementAndGet();
                            }
                        }
                    } finally {
                        queued.forEach(com.platform.migrationservice.migration.ledger.LeaseHeartbeat.Lease::close);
                    }
                    break; // 한 잡의 배치를 끝냈으면 다음 잡으로(공정성)
                }
            } catch (RuntimeException e) {
                log.error("이관 워커 루프 오류: lane={}", lane, e);
            }
            if (!didWork) {
                sleep(properties.idleSleep().toMillis());
            }
        }
    }

    private boolean mayClaim(MigrationLane lane, MigrationJob job) {
        if (lane == MigrationLane.BYTES && !staging.acceptsBytes()) {
            return false;
        }
        if (lane == MigrationLane.META && !staging.acceptsBytes()) {
            // META도 산출물(스냅샷·IR)을 스테이징에 쓴다(72 #6) — 꽉 찼으면 새로 집지 않는다. WRITE는 끝내면서 산출물을
            // 지우므로 막지 않는다(막으면 비울 수단이 없다).
            return false;
        }
        if (lane == MigrationLane.META) {
            long backlog = writeBacklog(job.getId());
            return backlog < properties.writeBacklogLimit();
        }
        return true;
    }

    /** WRITE 풀이 아직 못 집은 항목 수(2초 캐시). */
    private long writeBacklog(long jobId) {
        long now = System.nanoTime();
        long[] cached = backlogCache.get(jobId);
        if (cached != null && now - cached[0] < JOB_CACHE_NANOS) {
            return cached[1];
        }
        MigrationCounters.Snapshot snapshot = counters.read(jobId);
        long backlog = 0;
        for (String stage : List.of("MEDIA_COPY", "RESOLVE", "VERIFY")) {
            backlog += snapshot.countStage("PAGE", stage, MigrationItemStatus.PENDING);
        }
        backlogCache.put(jobId, new long[]{now, backlog});
        return backlog;
    }

    private List<MigrationJob> runningJobs() {
        long now = System.nanoTime();
        if (now - cachedAt > JOB_CACHE_NANOS) {
            cachedJobs = jobs.findByStatusOrderByCreatedAtAscIdAsc(MigrationJobStatus.RUNNING);
            cachedAt = now;
        }
        return cachedJobs;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
