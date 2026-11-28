package com.platform.migrationservice.migration.worker;

import com.platform.migrationservice.migration.confluence.link.MigrationLinkFixupService;
import com.platform.migrationservice.migration.ledger.MigrationCounters;
import com.platform.migrationservice.migration.model.MigrationIssueSeverity;
import com.platform.migrationservice.migration.model.MigrationItemStatus;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationJobOptions;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.verify.MigrationReconciliationService;
import com.platform.migrationservice.wiki.WikiImportApi;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 내구성 마감(Codex 64 #2). 항목이 다 끝나면 잡은 RUNNING으로 남고 {@code finalize_phase}가
 * LINK_FIXUP → RECONCILING → REINDEXING 순으로 원장에서 돈다. 마지막 펜싱 트랜잭션에서만 status를 terminal로 바꾸고
 * 그때 원본 자격증명을 파기한다 — 커밋 직후 프로세스가 죽어도 남은 단계는 lease 만료 뒤 다른 노드가 이어받는다.
 *
 * <ul>
 *   <li><b>점유</b>: 단계마다 owner·새 claim token·lease를 원자적으로 잡고(준비 시각이 지났고 lease가 없거나 만료된 잡만),
 *       긴 단계(대조 수 시간)는 lease/3마다 token 조건으로 연장한다. 단계 전환·결말 확정도 token 조건 — 0건이면 버린다.</li>
 *   <li><b>일시 장애</b>(위키 429·연결 실패·5xx): 단계는 그대로, {@code finalize_ready_at}만 Retry-After(없으면 지수
 *       백오프)만큼 미룬다. 링크 정리 커서는 확정된 문서 뒤에만 남으므로 그 자리부터 잇는다(64 #3).</li>
 *   <li><b>영구 실패</b>: 이슈를 남기고 다음 단계로 간다. 결말이 COMPLETED였으면 COMPLETED_WITH_WARNINGS로 올린다.</li>
 *   <li><b>대조</b>는 자동으로 돌지만 {@code explained=true}를 완료 조건으로 삼지 않는다(W3 이전 문서처럼 설명 안 되는
 *       차이가 정상일 수 있다). 실제 차이(gap &gt; 0)나 대조 자체의 반복 실패만 경고로 올린다.</li>
 * </ul>
 *
 * 마감 중(phase 있음)에는 재시도·건너뛰기·첨부 재시도·수동 링크 정리를 409로 막는다({@link #requireNotFinalizing}).
 * 일시정지·취소는 단계를 지우고 진행한다(재개하면 소진 판정부터 다시 — 링크 커서는 남는다).
 */
@Service
@Slf4j
public class MigrationFinalizer {

    public static final String RECONCILIATION_FAILED = "RECONCILIATION_FAILED";
    static final int MAX_PHASE_ATTEMPTS = 8;
    private static final Duration BACKOFF_BASE = Duration.ofSeconds(30);
    private static final Duration BACKOFF_MAX = Duration.ofMinutes(30);

    public enum Phase { LINK_FIXUP, RECONCILING, REINDEXING }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final MigrationJobRepository jobs;
    private final MigrationCounters counters;
    private final MigrationLinkFixupService linkFixup;
    private final MigrationReconciliationService reconciliation;
    private final MigrationJobIssueWriter jobIssues;
    private final WikiImportApi wiki;
    private final MigrationWorkerProperties properties;
    private final MigrationMetrics metrics;
    private final boolean reconcile;
    private final ScheduledExecutorService leaseKeeper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "migration-finalize-lease");
        thread.setDaemon(true);
        return thread;
    });

    public MigrationFinalizer(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                              MigrationJobRepository jobs, MigrationCounters counters,
                              @Lazy MigrationLinkFixupService linkFixup,
                              @Lazy MigrationReconciliationService reconciliation, MigrationJobIssueWriter jobIssues,
                              WikiImportApi wiki, MigrationWorkerProperties properties, MigrationMetrics metrics,
                              @org.springframework.beans.factory.annotation.Value(
                                      "${platform.migration.finalize.reconcile:true}") boolean reconcile) {
        this.reconcile = reconcile;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
        this.jobs = jobs;
        this.counters = counters;
        this.linkFixup = linkFixup;
        this.reconciliation = reconciliation;
        this.jobIssues = jobIssues;
        this.wiki = wiki;
        this.properties = properties;
        this.metrics = metrics;
    }

    // -- 시작·조회 ---------------------------------------------------------------

    /** 항목 소진 — 결말을 정하고 첫 단계를 건다(호출부 트랜잭션, 잡 행 잠금 상태). */
    public void begin(long jobId, MigrationJobStatus outcome, Instant now) {
        jdbc.update("""
                UPDATE migration_job SET finalize_phase = 'LINK_FIXUP', finalize_outcome = ?, finalize_ready_at = ?,
                       finalize_started_at = ?, finalize_attempt = 0, finalize_last_error_code = NULL,
                       finalize_owner = NULL, finalize_claim_token = NULL, finalize_lease_expires_at = NULL
                 WHERE id = ? AND status = 'RUNNING' AND finalize_phase IS NULL
                """, outcome.name(), ts(now), ts(now), jobId);
    }

    public boolean isFinalizing(long jobId) {
        List<String> phase = jdbc.queryForList("SELECT finalize_phase FROM migration_job WHERE id = ?", String.class,
                jobId);
        return !phase.isEmpty() && phase.get(0) != null;
    }

    /** 마감 중이면 409 — 원장을 바꾸는 운영 조작(재시도·건너뛰기·첨부 재시도·수동 링크 정리) 전에. */
    public void requireNotFinalizing(long jobId) {
        if (isFinalizing(jobId)) {
            throw new com.platform.common.error.ConflictException(
                    "작업을 마무리하는 중입니다(링크 정리·대조·재색인) — 끝난 뒤 다시 시도하세요");
        }
    }

    /** 일시정지·취소 — 단계를 지운다(같은 트랜잭션에서 status를 바꾸기 <b>전에</b> 부른다). */
    public void abandon(long jobId) {
        jdbc.update("""
                UPDATE migration_job SET finalize_phase = NULL, finalize_outcome = NULL, finalize_ready_at = NULL,
                       finalize_owner = NULL, finalize_claim_token = NULL, finalize_lease_expires_at = NULL,
                       finalize_attempt = 0
                 WHERE id = ?
                """, jobId);
    }

    /** 화면용 — 단계와 예정 결말(마감 중이 아니면 null). */
    public record State(String phase, String intendedStatus) {
    }

    public State state(long jobId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT finalize_phase, finalize_outcome FROM migration_job WHERE id = ?", jobId);
        if (rows.isEmpty() || rows.get(0).get("finalize_phase") == null) {
            return new State(null, null);
        }
        return new State((String) rows.get(0).get("finalize_phase"), (String) rows.get(0).get("finalize_outcome"));
    }

    // -- 구동 ------------------------------------------------------------------

    /** 정비 루프 — 준비된 마감 단계를 집어 돈다. */
    public void sweep(Instant now) {
        List<Long> due = jdbc.queryForList("""
                SELECT id FROM migration_job
                 WHERE status = 'RUNNING' AND finalize_phase IS NOT NULL AND finalize_ready_at <= ?
                   AND (finalize_lease_expires_at IS NULL OR finalize_lease_expires_at < ?)
                 ORDER BY finalize_ready_at, id LIMIT 20
                """, Long.class, ts(now), ts(now));
        for (Long jobId : due) {
            drive(jobId, () -> now);
        }
    }

    /** 이 잡의 준비된 단계를 끝까지(또는 미뤄질 때까지) 돈다. @return 잡이 terminal로 끝났으면 그 상태 */
    public MigrationJobStatus drive(long jobId, Supplier<Instant> clock) {
        for (int guard = 0; guard < 16; guard++) {
            Instant now = clock.get();
            String token = UUID.randomUUID().toString();
            List<String> claimed = jdbc.queryForList("""
                    UPDATE migration_job SET finalize_owner = ?, finalize_claim_token = ?, finalize_lease_expires_at = ?
                     WHERE id = ? AND status = 'RUNNING' AND finalize_phase IS NOT NULL AND finalize_ready_at <= ?
                       AND (finalize_lease_expires_at IS NULL OR finalize_lease_expires_at < ?)
                    RETURNING finalize_phase
                    """, String.class, properties.workerId(), token, ts(now.plus(properties.lease())), jobId,
                    ts(now), ts(now));
            if (claimed.isEmpty()) {
                return null;
            }
            Phase phase = Phase.valueOf(claimed.get(0));
            ScheduledFuture<?> keeper = keepLease(jobId, token);
            Step step;
            try {
                step = run(jobId, phase);
            } catch (MigrationStageException e) {
                step = e.isRetryable() ? Step.retry(e) : Step.permanent(e.getCode());
            } catch (RuntimeException e) {
                log.warn("이관 마감 단계 예외: job={} phase={}", jobId, phase, e);
                step = Step.retry(MigrationStageException.retryable("FINALIZE_UNEXPECTED"));
            } finally {
                keeper.cancel(false);
            }
            MigrationJobStatus terminal = advance(jobId, token, phase, step, clock.get());
            if (terminal != null) {
                return terminal;
            }
            if (step.retry() != null) {
                return null; // 미뤘다 — 정비 루프가 준비 시각에 다시 집는다
            }
        }
        return null;
    }

    private record Step(MigrationStageException retry, String permanentCode, boolean warn) {
        static Step ok(boolean warn) {
            return new Step(null, null, warn);
        }

        static Step retry(MigrationStageException e) {
            return new Step(e, null, false);
        }

        static Step permanent(String code) {
            return new Step(null, code, true);
        }
    }

    private Step run(long jobId, Phase phase) {
        MigrationJob job = jobs.findById(jobId).orElseThrow();
        boolean writes = job.getMode() == MigrationJobMode.IMPORT;
        return switch (phase) {
            case LINK_FIXUP -> {
                if (!writes) {
                    yield Step.ok(false);
                }
                MigrationLinkFixupService.Result result = linkFixup.run(jobId);
                yield Step.ok(result.failed() > 0);
            }
            case RECONCILING -> {
                if (!writes || !reconcile) {
                    yield Step.ok(false);
                }
                try {
                    MigrationReconciliationService.Report report = reconciliation.runNow(jobId);
                    yield Step.ok(report.gapCount() > 0);
                } catch (RuntimeException e) {
                    jdbc.update("UPDATE migration_reconciliation SET status = 'FAILED', error = ? WHERE job_id = ?",
                            abbreviate(String.valueOf(e.getMessage())), jobId);
                    throw e instanceof MigrationStageException stage ? stage
                            : MigrationStageException.retryable(RECONCILIATION_FAILED);
                }
            }
            case REINDEXING -> Step.ok(reindex(job));
        };
    }

    /** 색인을 보류한 잡이면 대상 스페이스마다 재색인(E-2.8). 일시 장애는 올리고, 거부는 이슈 + 경고. */
    private boolean reindex(MigrationJob job) {
        if (job.getMode() != MigrationJobMode.IMPORT
                || !MigrationJobOptions.parse(job.getOptionsJson()).deferIndexing()
                || counters.read(job.getId()).count("PAGE", MigrationItemStatus.COMPLETED) == 0) {
            return false;
        }
        Set<Long> spaces = new LinkedHashSet<>();
        if (job.getTargetSpaceId() != null) {
            spaces.add(job.getTargetSpaceId());
        }
        spaces.addAll(jdbc.queryForList(
                "SELECT target_space_id FROM migration_space_mapping WHERE job_id = ? AND target_space_id IS NOT NULL "
                        + "ORDER BY target_space_id", Long.class, job.getId()));
        boolean warn = false;
        for (Long spaceId : spaces) {
            try {
                wiki.reindexSpace(job.getRequestedBy(), spaceId);
            } catch (MigrationStageException e) {
                if (e.isRetryable()) {
                    throw e; // 재색인은 멱등 — 앞 스페이스를 다시 불러도 해가 없다
                }
                jobIssues.record(job.getId(), MigrationIssueSeverity.ERROR, MigrationWorkerService.REINDEX_FAILED,
                        "space:" + spaceId);
                warn = true;
            }
        }
        return warn;
    }

    /** 결과 반영 — 다음 단계·미루기·결말 확정. 모두 claim token 조건(0건이면 다른 노드가 넘겨받은 것 — 버린다). */
    private MigrationJobStatus advance(long jobId, String token, Phase phase, Step step, Instant now) {
        return tx.execute(status -> {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT finalize_phase, finalize_attempt FROM migration_job
                     WHERE id = ? AND finalize_claim_token = ? AND finalize_phase = ? FOR UPDATE
                    """, jobId, token, phase.name());
            if (rows.isEmpty()) {
                log.warn("마감 단계 점유를 잃었다 — 결과를 버린다: job={} phase={}", jobId, phase);
                return null;
            }
            int attempt = ((Number) rows.get(0).get("finalize_attempt")).intValue();
            if (step.retry() != null && attempt + 1 < MAX_PHASE_ATTEMPTS) {
                Duration delay = step.retry().getRetryAfter() != null && !step.retry().getRetryAfter().isNegative()
                        ? step.retry().getRetryAfter() : backoff(attempt);
                jdbc.update("""
                        UPDATE migration_job SET finalize_ready_at = ?, finalize_attempt = finalize_attempt + 1,
                               finalize_last_error_code = ?, finalize_owner = NULL, finalize_claim_token = NULL,
                               finalize_lease_expires_at = NULL
                         WHERE id = ?
                        """, ts(now.plus(delay)), step.retry().getCode(), jobId);
                log.info("이관 마감 단계를 미룬다: job={} phase={} code={} 대기={}", jobId, phase,
                        step.retry().getCode(), delay);
                return null;
            }
            boolean warn = step.warn() || step.retry() != null;
            if (step.retry() != null || step.permanentCode() != null) {
                String code = step.retry() != null ? step.retry().getCode() : step.permanentCode();
                String issue = phase == Phase.RECONCILING ? RECONCILIATION_FAILED
                        : phase == Phase.LINK_FIXUP ? MigrationJobIssueWriter.LINK_FIXUP_FAILED
                        : MigrationWorkerService.REINDEX_FAILED;
                jobIssues.record(jobId, MigrationIssueSeverity.ERROR, issue, "finalize:" + code);
            }
            if (warn) {
                jdbc.update("UPDATE migration_job SET finalize_outcome = 'COMPLETED_WITH_WARNINGS' "
                        + "WHERE id = ? AND finalize_outcome = 'COMPLETED'", jobId);
            }
            Phase next = phase.ordinal() + 1 < Phase.values().length ? Phase.values()[phase.ordinal() + 1] : null;
            if (next != null) {
                jdbc.update("""
                        UPDATE migration_job SET finalize_phase = ?, finalize_ready_at = ?, finalize_attempt = 0,
                               finalize_last_error_code = NULL, finalize_owner = NULL, finalize_claim_token = NULL,
                               finalize_lease_expires_at = NULL
                         WHERE id = ?
                        """, next.name(), ts(now), jobId);
                return null;
            }
            return complete(jobId, now);
        });
    }

    /** 결말 확정 — status terminal, 실행 닫기, 자격증명 파기·산출물 보존 기한. */
    private MigrationJobStatus complete(long jobId, Instant now) {
        MigrationJob job = jobs.findByIdForUpdate(jobId).orElseThrow();
        if (counters.read(jobId).active() > 0) {
            // 마감 중에 항목이 다시 열렸다(막아 두었지만 방어) — 마감을 접고 소진 판정부터 다시.
            abandon(jobId);
            return null;
        }
        String outcome = jdbc.queryForObject("SELECT finalize_outcome FROM migration_job WHERE id = ?", String.class,
                jobId);
        abandon(jobId);
        switch (MigrationJobStatus.valueOf(outcome)) {
            case FAILED -> job.fail(now);
            case COMPLETED_WITH_WARNINGS -> job.completeWithWarnings(now);
            default -> job.complete(now);
        }
        if (MigrationJobOptions.parse(job.getOptionsJson()).forgetCredentials()) {
            jdbc.update("""
                    UPDATE migration_source SET auth_token = NULL, credentials_forgotten_at = ?, updated_at = now(),
                           lock_version = lock_version + 1
                     WHERE job_id = ? AND auth_token IS NOT NULL
                    """, ts(now), jobId);
        }
        // 링크 정리가 끝났으니 7일 뒤 마크다운 산출물까지 지운다(S-09).
        job.schedulePayloadPurge(now.plus(Duration.ofDays(7)));
        jobs.saveAndFlush(job);
        jdbc.update("UPDATE migration_run SET status = ?, completed_at = ? WHERE job_id = ? AND completed_at IS NULL",
                job.getStatus().name(), ts(now), jobId);
        log.info("이관 잡 마감: job={} status={}", jobId, job.getStatus());
        return job.getStatus();
    }

    private ScheduledFuture<?> keepLease(long jobId, String token) {
        long period = Math.max(1000, properties.lease().toMillis() / 3);
        return leaseKeeper.scheduleAtFixedRate(() -> {
            try {
                jdbc.update("UPDATE migration_job SET finalize_lease_expires_at = ? WHERE id = ? AND finalize_claim_token = ?",
                        ts(Instant.now().plus(properties.lease())), jobId, token);
            } catch (RuntimeException e) {
                log.warn("마감 lease 연장 실패: job={}", jobId, e);
            }
        }, period, period, TimeUnit.MILLISECONDS);
    }

    private static Duration backoff(int attempt) {
        Duration delay = BACKOFF_BASE.multipliedBy(1L << Math.min(attempt, 10));
        return delay.compareTo(BACKOFF_MAX) > 0 ? BACKOFF_MAX : delay;
    }

    private static String abbreviate(String value) {
        return value.length() <= 250 ? value : value.substring(0, 250);
    }

    private static Timestamp ts(Instant value) {
        return Timestamp.from(value);
    }

    @jakarta.annotation.PreDestroy
    void shutdown() {
        leaseKeeper.shutdownNow();
    }
}
