package com.platform.migrationservice.migration.discovery;

import com.platform.common.error.ConflictException;
import com.platform.common.error.NotFoundException;
import com.platform.migrationservice.migration.MigrationItemIntake;
import com.platform.migrationservice.migration.model.MigrationDiscoveryState;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.migration.worker.MigrationWorkerProperties;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 비동기 발견(감사 S-22~S-24). HTTP 요청은 상태를 RUNNING으로 바꾸고 202를 돌려줄 뿐이고, 실제 순회는
 * 이 러너의 전용 스레드가 한다. 노드가 죽으면 발견 lease가 만료되고, 다른 노드의 정비 루프가
 * {@link #resumeExpired}로 체크포인트부터 잇는다. 같은 잡에 발견이 두 벌 돌지 않는다(lease 소유자 한 명).
 */
@Component
@Slf4j
public class MigrationDiscoveryRunner {

    public static final String SOURCE_UNSUPPORTED = "DISCOVERY_SOURCE_UNSUPPORTED";
    public static final String UNEXPECTED = "DISCOVERY_UNEXPECTED_FAILURE";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final MigrationJobRepository jobs;
    private final MigrationSourceRepository sources;
    private final MigrationItemIntake intake;
    private final MigrationDiscoverySourceRegistry registry;
    private final MigrationWorkerProperties worker;
    private final org.springframework.beans.factory.ObjectProvider<DeltaScanListener> deltaListeners;
    /**
     * 고정 크기 실행기 + 제한 큐(64 #10) — 잡이 수백 개여도 발견 스레드가 무한히 늘지 않는다. 넘치면 lease를 바로
     * 만료시켜 정비 루프가 여유가 생길 때 넘겨받게 한다.
     */
    private final java.util.concurrent.ThreadPoolExecutor executor;

    public MigrationDiscoveryRunner(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                                    MigrationJobRepository jobs, MigrationSourceRepository sources,
                                    MigrationItemIntake intake, MigrationDiscoverySourceRegistry registry,
                                    MigrationWorkerProperties worker,
                                    org.springframework.beans.factory.ObjectProvider<DeltaScanListener> deltaListeners,
                                    @org.springframework.beans.factory.annotation.Value("${platform.migration.discovery.threads:4}")
                                    int threads,
                                    @org.springframework.beans.factory.annotation.Value("${platform.migration.discovery.queue:32}")
                                    int queue) {
        this.executor = new java.util.concurrent.ThreadPoolExecutor(Math.max(1, threads), Math.max(1, threads),
                60, java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(Math.max(1, queue)),
                runnable -> {
                    Thread thread = new Thread(runnable, "migration-discovery");
                    thread.setDaemon(true);
                    return thread;
                });
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
        this.jobs = jobs;
        this.sources = sources;
        this.intake = intake;
        this.registry = registry;
        this.worker = worker;
        this.deltaListeners = deltaListeners;
    }

    /** 이번 실행의 집계. 재개된 실행이면 재개 이후분만이다. */
    public record Tally(long discovered, long enqueued) {
    }

    /**
     * 발견을 시작한다(비동기). 이미 이 잡의 발견이 살아 있으면 새로 시작하지 않고 그대로 둔다(멱등).
     * 끝난 발견을 다시 누르면 처음부터 다시 훑는다 — 이미 담긴 항목은 upsert라 늘지 않는다.
     * 실패한 발견을 다시 누르면 마지막 체크포인트부터 잇는다.
     */
    public MigrationDiscoveryState request(long jobId, Instant now) {
        String token = begin(jobId, now, null);
        if (token != null) {
            submit(jobId, now, token);
        }
        return MigrationDiscoveryState.RUNNING;
    }

    /**
     * 델타 실행의 발견(W6). 잡은 RUNNING이고, 이미 담긴 항목은 원본 상태 지문이 바뀐 것만 처음 단계로 되돌린다.
     * 끝나면 삭제 감지({@link DeltaScanListener})를 돌린다.
     */
    public MigrationDiscoveryState requestDelta(long jobId, long runId, Instant now) {
        String token = begin(jobId, now, runId);
        if (token != null) {
            submit(jobId, now, token);
        }
        return MigrationDiscoveryState.RUNNING;
    }

    /**
     * 델타 발견 점유만 — <b>호출자의 트랜잭션 안에서</b>(재오픈과 함께 커밋되도록). 점유는 discovery_state RUNNING + lease라,
     * 커밋 뒤 {@link #launchClaimed} 전에 죽어도 lease가 끝나면 정비 루프가 넘겨받는다.
     */
    public boolean claimDelta(long jobId, long runId, Instant now) {
        return begin(jobId, now, runId) != null;
    }

    /** {@link #claimDelta}로 점유한 발견을 돌린다(커밋 뒤). */
    public void launchClaimed(long jobId, Instant now, boolean synchronous) {
        // 점유 때 발급한 펜싱 토큰으로 돈다(64 #10) — 그 사이 넘겨받혔으면 첫 쓰기에서 멈춘다.
        String token = jdbc.queryForObject("SELECT discovery_token FROM migration_job WHERE id = ?", String.class, jobId);
        if (synchronous) {
            run(jobId, now, true, token);
            return;
        }
        submit(jobId, now, token);
    }

    private void submit(long jobId, Instant now, String token) {
        try {
            executor.execute(() -> runSafely(jobId, now, false, token));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // 발견 스레드가 다 찼다 — lease를 바로 만료시켜 두면 정비 루프가 여유가 생길 때 이어받는다.
            log.warn("발견 실행기가 가득 찼다 — 나중에 이어받는다: job={}", jobId);
            jdbc.update("UPDATE migration_job SET discovery_lease_expires_at = ? WHERE id = ? AND discovery_token = ?",
                    Timestamp.from(now), jobId, token);
        }
    }

    /** 델타 발견을 지금 스레드에서(테스트·도구). */
    public Tally runDeltaNow(long jobId, long runId, Instant now) {
        String token = begin(jobId, now, runId);
        if (token == null) {
            throw new ConflictException("이 작업의 원본 발견이 이미 진행 중입니다");
        }
        return run(jobId, now, true, token);
    }

    /** 같은 일을 지금 스레드에서 끝까지 한다(테스트·동기 호출). 실패는 그대로 던진다. */
    public Tally runNow(long jobId, Instant now) {
        String token = begin(jobId, now, null);
        if (token == null) {
            throw new ConflictException("이 작업의 원본 발견이 이미 진행 중입니다");
        }
        return run(jobId, now, true, token);
    }

    /**
     * lease가 만료된 RUNNING 발견을 이 노드가 넘겨받아 잇는다(정비 루프). 넘겨받을 때마다 새 토큰을 발급한다(64 #10) —
     * 늦게 돌아온 옛 실행(같은 노드의 다른 스레드 포함)의 배치·커서 저장·마감은 토큰이 달라 버려진다. 실행기에 남은
     * 자리만큼만 넘겨받는다.
     */
    public int resumeExpired(Instant now) {
        int free = executor.getMaximumPoolSize() - executor.getActiveCount() - executor.getQueue().size();
        int taken = 0;
        while (taken < free) {
            String token = java.util.UUID.randomUUID().toString();
            List<Long> rows = jdbc.queryForList("""
                    UPDATE migration_job SET discovery_owner = ?, discovery_token = ?, discovery_lease_expires_at = ?,
                           lock_version = lock_version + 1
                     WHERE id = (SELECT id FROM migration_job
                                  WHERE discovery_state = 'RUNNING' AND status IN ('PENDING', 'RUNNING')
                                    AND (discovery_lease_expires_at IS NULL OR discovery_lease_expires_at <= ?)
                                  ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED)
                    RETURNING id
                    """, Long.class, worker.workerId(), token, Timestamp.from(now.plus(worker.lease())),
                    Timestamp.from(now));
            if (rows.isEmpty()) {
                break;
            }
            long jobId = rows.get(0);
            log.info("만료된 발견을 넘겨받아 체크포인트부터 잇는다: job={}", jobId);
            submit(jobId, Instant.now(), token);
            taken++;
        }
        return taken;
    }

    /** @return 이 실행의 펜싱 토큰, 이미 살아 있는 발견이 있으면 null */
    private String begin(long jobId, Instant now, Long deltaRun) {
        String token = java.util.UUID.randomUUID().toString();
        Boolean started = tx.execute(status -> {
            MigrationJob job = jobs.findByIdForUpdate(jobId)
                    .orElseThrow(() -> new NotFoundException("마이그레이션 작업을 찾을 수 없습니다: " + jobId));
            MigrationJobStatus expected = deltaRun == null ? MigrationJobStatus.PENDING : MigrationJobStatus.RUNNING;
            if (job.getStatus() != expected) {
                throw new ConflictException("이미 시작된 job에는 원본을 추가할 수 없습니다: " + job.getStatus());
            }
            Map<String, Object> row = jdbc.queryForMap(
                    "SELECT discovery_state, discovery_lease_expires_at FROM migration_job WHERE id = ?", jobId);
            Timestamp lease = (Timestamp) row.get("discovery_lease_expires_at");
            if ("RUNNING".equals(row.get("discovery_state")) && lease != null && lease.toInstant().isAfter(now)) {
                return false;
            }
            // 끝난 발견(DONE)을 다시 누르면 처음부터 다시 훑는다. 실패했거나 lease가 끊긴 발견은 체크포인트를
            // 남겨 두고 그 자리부터 잇는다(AC-1.2).
            if ("DONE".equals(row.get("discovery_state")) || "IDLE".equals(row.get("discovery_state"))) {
                jdbc.update("DELETE FROM migration_discovery_checkpoint WHERE job_id = ? AND cursor_key <> 'link-fixup'",
                        jobId);
            }
            if (deltaRun != null) {
                // 델타는 언제나 원본 목록을 처음부터 다시 훑는다(삭제 감지가 전체 목록을 전제한다).
                jdbc.update("DELETE FROM migration_discovery_checkpoint WHERE job_id = ? AND cursor_key <> 'link-fixup'",
                        jobId);
            }
            jdbc.update("""
                    INSERT INTO migration_discovery_checkpoint (job_id, cursor_key, cursor, done, updated_at)
                    VALUES (?, 'delta-run', ?, false, now())
                    ON CONFLICT (job_id, cursor_key) DO UPDATE SET cursor = EXCLUDED.cursor, updated_at = now()
                    """, jobId, deltaRun == null ? null : String.valueOf(deltaRun));
            jdbc.update("""
                    UPDATE migration_job SET discovery_state = 'RUNNING', discovery_error = NULL,
                           discovery_owner = ?, discovery_token = ?, discovery_lease_expires_at = ?,
                           discovery_started_at = ?, discovery_finished_at = NULL, lock_version = lock_version + 1
                     WHERE id = ?
                    """, worker.workerId(), token, Timestamp.from(now.plus(worker.lease())), Timestamp.from(now), jobId);
            return true;
        });
        return Boolean.TRUE.equals(started) ? token : null;
    }

    private void runSafely(long jobId, Instant now, boolean rethrow, String token) {
        try {
            run(jobId, now, rethrow, token);
        } catch (RuntimeException e) {
            log.warn("발견 실패: job={}", jobId, e);
        }
    }

    /** 넘겨받혀 토큰이 바뀌었다 — 이 실행은 조용히 멈춘다(마감·커서 저장 없이). */
    static final class FencedOut extends RuntimeException {
        FencedOut() {
            super("discovery token superseded", null, false, false);
        }
    }

    private Tally run(long jobId, Instant now, boolean synchronous, String token) {
        MigrationJob job = jobs.findById(jobId).orElseThrow();
        MigrationDiscoverySource source = registry.find(job.getProvider()).orElse(null);
        if (source == null) {
            finish(jobId, MigrationDiscoveryState.FAILED, SOURCE_UNSUPPORTED, now, token);
            throw MigrationStageException.permanent(SOURCE_UNSUPPORTED);
        }
        Long deltaRun = deltaRunOf(jobId);
        Context context = new Context(jobId, now, sources.findById(jobId).orElse(null), deltaRun, token);
        while (true) {
            try {
                source.discover(context);
                if (!context.keepGoing()) {
                    log.info("발견을 멈췄다(취소 또는 lease 상실): job={}", jobId);
                    return context.tally();
                }
                if (deltaRun != null) {
                    // 원본 목록을 끝까지 훑었다 — 이번 실행에서 못 본 문서를 센다(삭제 후보는 2회 연속부터).
                    deltaListeners.orderedStream().forEach(listener -> listener.scanned(jobId, deltaRun, now, context.enqueued.get()));
                }
                if (!finish(jobId, MigrationDiscoveryState.DONE, null, now, token)) {
                    log.info("발견을 끝냈지만 다른 실행이 넘겨받았다 — 마감을 버린다: job={}", jobId);
                    return context.tally();
                }
                recordCount(jobId, now);
                log.info("발견 완료: job={} 이번 실행 발견={} 신규={}", jobId,
                        context.discovered.get(), context.enqueued.get());
                return context.tally();
            } catch (FencedOut e) {
                log.info("발견이 다른 실행에 넘어갔다 — 이 실행을 멈춘다: job={}", jobId);
                return context.tally();
            } catch (MigrationStageException e) {
                if (e.getKind() == MigrationStageException.Kind.THROTTLED && !synchronous) {
                    Duration wait = e.getRetryAfter() == null ? Duration.ofSeconds(30) : e.getRetryAfter();
                    log.info("발견 중 원본 속도 제한 — {}초 뒤 같은 커서에서 잇는다: job={}", wait.toSeconds(), jobId);
                    if (!sleepKeepingLease(context, wait)) {
                        return context.tally();
                    }
                    continue;
                }
                finish(jobId, MigrationDiscoveryState.FAILED, e.getCode(), now, token);
                throw e;
            } catch (RuntimeException e) {
                finish(jobId, MigrationDiscoveryState.FAILED, UNEXPECTED, now, token);
                throw e;
            }
        }
    }

    private boolean sleepKeepingLease(Context context, Duration wait) {
        long deadline = System.nanoTime() + wait.toNanos();
        while (System.nanoTime() < deadline) {
            if (!context.keepGoing()) {
                return false;
            }
            try {
                Thread.sleep(Math.min(5_000, Math.max(1, (deadline - System.nanoTime()) / 1_000_000)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    private Long deltaRunOf(long jobId) {
        List<String> rows = jdbc.queryForList(
                "SELECT cursor FROM migration_discovery_checkpoint WHERE job_id = ? AND cursor_key = 'delta-run'",
                String.class, jobId);
        return rows.isEmpty() || rows.get(0) == null ? null : Long.valueOf(rows.get(0));
    }

    private boolean finish(long jobId, MigrationDiscoveryState state, String error, Instant now, String token) {
        return jdbc.update("""
                UPDATE migration_job SET discovery_state = ?, discovery_error = ?, discovery_owner = NULL,
                       discovery_token = NULL, discovery_lease_expires_at = NULL, discovery_finished_at = ?,
                       lock_version = lock_version + 1
                 WHERE id = ? AND discovery_token = ?
                """, state.name(), error, Timestamp.from(now), jobId, token) == 1;
    }

    private void recordCount(long jobId, Instant now) {
        Long total = jdbc.queryForObject(
                "SELECT COALESCE(sum(n), 0) FROM migration_job_counter WHERE job_id = ? AND kind = 'PAGE'",
                Long.class, jobId);
        jdbc.update("""
                UPDATE migration_source SET discovered_count = ?, discovered_at = ?, updated_at = now(),
                       lock_version = lock_version + 1
                 WHERE job_id = ?
                """, (int) Math.min(Integer.MAX_VALUE, total == null ? 0 : total), Timestamp.from(now), jobId);
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    private final class Context implements DiscoveryContext {
        private final long jobId;
        private final Instant now;
        private final MigrationSource source;
        private final AtomicInteger discovered = new AtomicInteger();
        private final AtomicInteger enqueued = new AtomicInteger();
        private final Long deltaRun;
        private final String token;
        private long lastBeat = System.nanoTime();

        Context(long jobId, Instant now, MigrationSource source, Long deltaRun, String token) {
            this.jobId = jobId;
            this.now = now;
            this.source = source;
            this.deltaRun = deltaRun;
            this.token = token;
        }

        /**
         * 이 실행이 아직 발견의 주인인가 — 쓰기 트랜잭션 안에서 잡 행을 FOR SHARE로 잡고 본다(넘겨받기 UPDATE와
         * 직렬화). 아니면 {@link FencedOut}으로 멈춘다.
         */
        private void requireOwnership() {
            List<Long> held = jdbc.queryForList("""
                    SELECT id FROM migration_job WHERE id = ? AND discovery_token = ? AND discovery_state = 'RUNNING'
                       FOR SHARE
                    """, Long.class, jobId, token);
            if (held.isEmpty()) {
                throw new FencedOut();
            }
        }

        Tally tally() {
            return new Tally(discovered.get(), enqueued.get());
        }

        @Override
        public long jobId() {
            return jobId;
        }

        @Override
        public Instant now() {
            return now;
        }

        @Override
        public MigrationSource source() {
            return source;
        }

        @Override
        public Optional<String> cursor(String cursorKey) {
            List<String> rows = jdbc.queryForList(
                    "SELECT cursor FROM migration_discovery_checkpoint WHERE job_id = ? AND cursor_key = ?",
                    String.class, jobId, cursorKey);
            return rows.isEmpty() ? Optional.empty() : Optional.ofNullable(rows.get(0));
        }

        @Override
        public boolean isDone(String cursorKey) {
            List<Boolean> rows = jdbc.queryForList(
                    "SELECT done FROM migration_discovery_checkpoint WHERE job_id = ? AND cursor_key = ?",
                    Boolean.class, jobId, cursorKey);
            return !rows.isEmpty() && Boolean.TRUE.equals(rows.get(0));
        }

        @Override
        public int accept(String cursorKey, String nextCursor, List<DiscoveredItem> batch) {
            Integer added = tx.execute(status -> {
                requireOwnership();
                int inserted = deltaRun == null ? intake.upsertBatch(jobId, batch)
                        : intake.upsertDelta(jobId, deltaRun, batch);
                saveCursor(cursorKey, nextCursor, false, batch.size());
                return inserted;
            });
            int value = added == null ? 0 : added;
            discovered.addAndGet(batch.size());
            enqueued.addAndGet(value);
            return value;
        }

        @Override
        public int acceptBlobs(List<DiscoveredBlob> blobs) {
            Integer skipped = tx.execute(status -> {
                requireOwnership();
                return intake.upsertBlobs(jobId, blobs);
            });
            return skipped == null ? 0 : skipped;
        }

        @Override
        public void markDone(String cursorKey, String finalCursor) {
            tx.executeWithoutResult(status -> {
                requireOwnership();
                saveCursor(cursorKey, finalCursor, true, 0);
            });
        }

        @Override
        public void recordSourceName(String name) {
            if (name == null || name.isBlank()) {
                return;
            }
            String trimmed = name.trim();
            jdbc.update("UPDATE migration_source SET source_space_name = ?, updated_at = now(), "
                            + "lock_version = lock_version + 1 WHERE job_id = ?",
                    trimmed.length() <= 255 ? trimmed : trimmed.substring(0, 255), jobId);
        }

        @Override
        public boolean keepGoing() {
            long nanos = System.nanoTime();
            boolean beat = nanos - lastBeat >= worker.heartbeatInterval().toNanos();
            if (beat) {
                lastBeat = nanos;
                return jdbc.update("""
                        UPDATE migration_job SET discovery_lease_expires_at = ?
                         WHERE id = ? AND discovery_token = ? AND discovery_state = 'RUNNING' AND status IN ('PENDING', 'RUNNING')
                        """, Timestamp.from(Instant.now().plus(worker.lease())), jobId, token) == 1;
            }
            Integer alive = jdbc.queryForObject("""
                    SELECT count(*) FROM migration_job
                     WHERE id = ? AND discovery_token = ? AND discovery_state = 'RUNNING' AND status IN ('PENDING', 'RUNNING')
                    """, Integer.class, jobId, token);
            return alive != null && alive == 1;
        }

        private void saveCursor(String cursorKey, String cursor, boolean done, int added) {
            jdbc.update("""
                    INSERT INTO migration_discovery_checkpoint AS c (job_id, cursor_key, cursor, done, discovered, updated_at)
                    VALUES (?, ?, ?, ?, ?, now())
                    ON CONFLICT (job_id, cursor_key) DO UPDATE
                       SET cursor = EXCLUDED.cursor, done = EXCLUDED.done,
                           discovered = c.discovered + EXCLUDED.discovered, updated_at = now()
                    """, jobId, cursorKey, cursor, done, added);
        }
    }
}
