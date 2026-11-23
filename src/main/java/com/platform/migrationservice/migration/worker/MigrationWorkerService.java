package com.platform.migrationservice.migration.worker;

import com.platform.migrationservice.migration.MigrationPayloadStore;
import com.platform.migrationservice.migration.confluence.link.MigrationLinkFixupService;
import com.platform.migrationservice.migration.model.MigrationJobOptions;
import com.platform.migrationservice.migration.ledger.ClaimedItem;
import com.platform.migrationservice.migration.ledger.MigrationCounters;
import com.platform.migrationservice.migration.ledger.MigrationIssueRecorder;
import com.platform.migrationservice.migration.ledger.MigrationLedger;
import com.platform.migrationservice.migration.model.MigrationIssueSeverity;
import com.platform.migrationservice.migration.model.MigrationItemStatus;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.model.MigrationLane;
import com.platform.migrationservice.migration.model.MigrationDiscoveryState;
import com.platform.migrationservice.migration.model.MigrationStage;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * worker의 트랜잭션 단위. 점유·결과 기록은 짧은 트랜잭션으로 끊고, 실제 stage 실행(네트워크 I/O)은
 * {@link MigrationWorker}가 트랜잭션 밖에서 돌린다.
 *
 * <p>W1에서 바뀐 것(감사 S-11~S-14·S-29~S-31):
 * <ul>
 *   <li>잡 행을 잠그지 않는다. 점유는 {@link MigrationLedger}의 SKIP LOCKED 배치 claim이다.</li>
 *   <li>결과 반영은 claim_token 펜싱 UPDATE 한 문장이다. 진행 집계는 테이블 트리거가 같은 트랜잭션에서 맞춘다.</li>
 *   <li>THROTTLED·DEFERRED 실패는 시도 횟수를 소모하지 않고 ready_at만 미룬다.</li>
 *   <li>잡 마감은 집계 기반이다(active = 0). 데드레터 전량을 읽지 않는다.</li>
 * </ul>
 */
@Service
@Slf4j
public class MigrationWorkerService {

    /** 노드가 죽어 lease가 만료된 item을 회수했을 때 남기는 코드. */
    public static final String LEASE_EXPIRED = "WORKER_LEASE_EXPIRED";

    /** 색인 보류 잡의 마감 재색인 요청이 실패했다 — 옮긴 문서가 검색에 안 잡힌다. */
    public static final String REINDEX_FAILED = "REINDEX_FAILED";

    private static final Duration DEFER_MIN = Duration.ofSeconds(30);
    private static final Duration DEFER_MAX = Duration.ofMinutes(10);

    private final MigrationJobRepository jobs;
    private final MigrationLedger ledger;
    private final MigrationCounters counters;
    private final MigrationIssueRecorder issues;
    private final MigrationObjectMappingWriter objectMappings;
    private final MigrationRetryPolicy retryPolicy;
    private final MigrationWorkerProperties properties;
    private final MigrationLinkFixupService linkFixup;
    private final MigrationJobIssueWriter jobIssues;
    private final JdbcTemplate jdbc;
    private final MigrationMetrics metrics;
    private final MigrationPayloadStore payloads;
    private final com.platform.migrationservice.wiki.WikiImportApi wiki;
    private final TransactionTemplate tx;
    private final boolean linkFixupAsync;
    private final ExecutorService linkFixupExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "migration-link-fixup");
        thread.setDaemon(true);
        return thread;
    });

    public MigrationWorkerService(MigrationJobRepository jobs, MigrationLedger ledger, MigrationCounters counters,
                                  MigrationIssueRecorder issues, MigrationObjectMappingWriter objectMappings,
                                  MigrationRetryPolicy retryPolicy, MigrationWorkerProperties properties,
                                  MigrationLinkFixupService linkFixup, MigrationJobIssueWriter jobIssues,
                                  JdbcTemplate jdbc, MigrationMetrics metrics, MigrationPayloadStore payloads,
                                  com.platform.migrationservice.wiki.WikiImportApi wiki,
                                  PlatformTransactionManager transactionManager,
                                  @Value("${platform.migration.worker.link-fixup-async:true}") boolean linkFixupAsync) {
        this.jobs = jobs;
        this.ledger = ledger;
        this.counters = counters;
        this.issues = issues;
        this.objectMappings = objectMappings;
        this.retryPolicy = retryPolicy;
        this.properties = properties;
        this.linkFixup = linkFixup;
        this.jobIssues = jobIssues;
        this.jdbc = jdbc;
        this.metrics = metrics;
        this.payloads = payloads;
        this.wiki = wiki;
        this.tx = new TransactionTemplate(transactionManager);
        this.linkFixupAsync = linkFixupAsync;
    }

    /** 풀 구분 없이 하나를 점유한다(동기 경로). */
    @Transactional
    public Optional<MigrationStageWork> claimNext(long jobId, Instant now) {
        MigrationJob job = jobs.findById(jobId).orElse(null);
        if (job == null || job.getStatus() != MigrationJobStatus.RUNNING) {
            return Optional.empty();
        }
        long started = System.nanoTime();
        Optional<MigrationStageWork> claimed = ledger
                .claimAnyLane(jobId, properties.workerId(), now.plus(properties.lease()), now)
                .map(item -> toWork(job, item));
        metrics.claimLatency(System.nanoTime() - started);
        return claimed;
    }

    /** 한 풀(lane)에서 최대 n개. 운영 풀이 쓴다. */
    @Transactional
    public List<MigrationStageWork> claimBatch(MigrationJob job, MigrationLane lane, int limit, Instant now) {
        long started = System.nanoTime();
        List<ClaimedItem> claimed = ledger.claim(job.getId(), lane, limit, properties.workerId(),
                now.plus(properties.lease()), now);
        metrics.claimLatency(System.nanoTime() - started);
        List<MigrationStageWork> works = new ArrayList<>(claimed.size());
        for (ClaimedItem item : claimed) {
            works.add(toWork(job, item));
        }
        return works;
    }

    /** stage 성공 기록 — 다음 단계로 전진하고, 마지막 단계면 외부 object map을 갱신한다. */
    @Transactional
    public boolean recordSuccess(MigrationStageWork work, MigrationStageOutcome outcome, Instant now) {
        MigrationStage next = MigrationStage.values()[work.stage().ordinal() + 1];
        Optional<Long> targetPage = ledger.completeStage(work.jobId(), work.itemId(), work.claimToken(), next,
                outcome.targetPageId(), now);
        if (targetPage.isEmpty()) {
            discarded(work);
            return false;
        }
        for (MigrationStageIssue issue : outcome.issues()) {
            issues.record(work.jobId(), work.itemId(), issue.severity(), issue.code(), issue.sourcePath());
        }
        metrics.stageOutcome(work.provider(), work.stage(), "success");
        if (next == MigrationStage.DONE) {
            long pageId = targetPage.get();
            upsertObjectMapping(work, pageId < 0 ? null : pageId);
            // 문서가 끝났는데 남은 첨부 행은 이 문서가 더는 보내지 않는다 — 닫아야 잡이 마감된다.
            closeBlobs(work.jobId(), work.itemId(), "SKIPPED", "PAGE_DONE_WITHOUT_TRANSFER", now);
            afterCommit(() -> payloads.purgeOnDone(work.jobId(), work.itemId()));
        }
        return true;
    }

    /** 테스트·호환용 — itemId로 잡을 찾아 위 메서드를 부른다. */
    @Transactional
    public void recordSuccess(long itemId, String claimToken, MigrationStageOutcome outcome, Instant now) {
        workFor(itemId, claimToken).ifPresent(work -> recordSuccess(work, outcome, now));
    }

    /** stage 실패 기록 — 재시도·대기·데드레터. */
    @Transactional
    public void recordFailure(MigrationStageWork work, MigrationStageException failure, Instant now) {
        if (failure.isDeferral()) {
            Instant readyAt = now.plus(deferDelay(work, failure, now));
            if (!ledger.defer(work.jobId(), work.itemId(), work.claimToken(), failure.getCode(), readyAt, now)) {
                discarded(work);
                return;
            }
            metrics.stageOutcome(work.provider(), work.stage(),
                    failure.getKind() == MigrationStageException.Kind.THROTTLED ? "throttled" : "deferred");
            return;
        }
        if (failure.isRetryable() && retryPolicy.canRetry(work.attempt() - 1)) {
            if (!ledger.scheduleRetry(work.jobId(), work.itemId(), work.claimToken(), failure.getCode(),
                    retryPolicy.nextAttemptAt(work.attempt() - 1, now), now)) {
                discarded(work);
                return;
            }
            metrics.stageOutcome(work.provider(), work.stage(), "retry");
            return;
        }
        if (!ledger.deadLetter(work.jobId(), work.itemId(), work.claimToken(), failure.getCode(), now)) {
            discarded(work);
            return;
        }
        issues.record(work.jobId(), work.itemId(), MigrationIssueSeverity.ERROR, failure.getCode(),
                work.externalObjectId());
        closeBlobs(work.jobId(), work.itemId(), "DEAD_LETTER", "PAGE_DEAD_LETTER", now);
        metrics.stageOutcome(work.provider(), work.stage(), "dead_letter");
    }

    /** 테스트·호환용. */
    @Transactional
    public void recordFailure(long itemId, String claimToken, String errorCode, boolean retryable, Instant now) {
        workFor(itemId, claimToken).ifPresent(work -> recordFailure(work,
                new MigrationStageException(errorCode, retryable), now));
    }

    /**
     * lease가 만료된 RUNNING item을 회수한다. 회수도 한 번의 시도로 센다. 영향받은 잡은 마감 판정까지 한다.
     */
    public int reclaimExpiredLeases(Instant now) {
        MigrationLedger.ReclaimResult result = reclaimInTx(now);
        for (Long jobId : result.jobIds()) {
            finalizeJobIfDrained(jobId, now);
        }
        if (result.reclaimed() > 0) {
            log.warn("만료된 migration lease {}건을 회수했다", result.reclaimed());
        }
        return result.reclaimed();
    }

    /* 회수 UPDATE는 한 문장이라 그 자체로 원자적이다. 데드레터 이슈 기록은 그 뒤 별도 문장이다. */
    private MigrationLedger.ReclaimResult reclaimInTx(Instant now) {
        MigrationLedger.ReclaimResult result = ledger.reclaimExpired(now, properties.batchSize(),
                properties.maxAttempts(), properties.retryBackoff(), properties.retryBackoffMax(), LEASE_EXPIRED);
        for (MigrationLedger.LeaseKey dead : result.deadLettered()) {
            closeBlobs(dead.jobId(), dead.id(), "DEAD_LETTER", "PAGE_DEAD_LETTER", now);
            issues.record(dead.jobId(), dead.id(), MigrationIssueSeverity.ERROR, LEASE_EXPIRED,
                    ledger.externalObjectId(dead.jobId(), dead.id()));
        }
        return result;
    }

    /**
     * 남은 처리 대상이 없으면 job을 마감한다. 데드레터가 하나라도 있으면 FAILED다. 집계만 읽는다.
     * 발견이 아직 도는 잡은 마감하지 않는다(뒤에 항목이 더 들어온다).
     */
    public Optional<MigrationJobStatus> finalizeJobIfDrained(long jobId, Instant now) {
        // 같은 클래스 안에서 불러도(회수 경로) 트랜잭션이 열리게 TransactionTemplate으로 감싼다.
        Optional<MigrationJobStatus> result = tx.execute(status -> finalizeInTx(jobId, now));
        return result == null ? Optional.empty() : result;
    }

    private Optional<MigrationJobStatus> finalizeInTx(long jobId, Instant now) {
        MigrationCounters.Snapshot snapshot = counters.read(jobId);
        if (snapshot.active() > 0) {
            return Optional.empty();
        }
        MigrationJob job = jobs.findByIdForUpdate(jobId).orElse(null);
        if (job == null || job.getStatus() != MigrationJobStatus.RUNNING
                || job.getDiscoveryState() == MigrationDiscoveryState.RUNNING) {
            return Optional.empty();
        }
        // 잠금을 잡은 뒤 다시 본다 — 그 사이 발견이 항목을 더 넣었을 수 있다.
        snapshot = counters.read(jobId);
        if (snapshot.active() > 0) {
            return Optional.empty();
        }
        // 결말(11-23 확정): 문서 데드레터 → FAILED. 건너뛴 문서(승인된 손실) 또는 옮기지 못한 첨부(blob 데드레터)
        // → COMPLETED_WITH_WARNINGS — 첨부 손실이 COMPLETED 뒤에 숨지 않게. 첨부는 POST /blobs/retry로 되살린다.
        long dead = snapshot.count("PAGE", MigrationItemStatus.DEAD_LETTER);
        long skipped = snapshot.count("PAGE", MigrationItemStatus.SKIPPED);
        long deadBlobs = snapshot.count("BLOB", MigrationItemStatus.DEAD_LETTER);
        if (dead > 0) {
            job.fail(now);
        } else if (skipped > 0 || deadBlobs > 0) {
            job.completeWithWarnings(now);
        } else {
            job.complete(now);
        }
        jobs.saveAndFlush(job);
        jdbc.update("UPDATE migration_run SET status = ?, completed_at = ? WHERE job_id = ? AND completed_at IS NULL",
                job.getStatus().name(), java.sql.Timestamp.from(now), jobId);
        forgetCredentials(job, now);
        log.info("이관 잡 마감: job={} status={} deadLetters={}", jobId, job.getStatus(), dead);
        scheduleLinkFixup(jobId);
        return Optional.of(job.getStatus());
    }

    /**
     * 잡이 끝났으니 임시 링크를 마저 잇는다(M2 §4.2). **커밋 뒤에** 돈다. 운영에서는 전용 스레드로
     * 넘겨 마감을 부른 스레드(정비 루프)를 몇 시간씩 붙잡지 않는다(S-45 — 원장화는 W5).
     */
    private void scheduleLinkFixup(long jobId) {
        Runnable task = () -> runLinkFixup(jobId);
        Runnable dispatch = linkFixupAsync ? () -> linkFixupExecutor.execute(task) : task;
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            dispatch.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                dispatch.run();
            }
        });
    }

    /** 끝난 잡의 원본 자격증명 파기(옵션 forgetCredentials, 기본 true, C-8). 같은 트랜잭션. */
    private void forgetCredentials(MigrationJob job, Instant now) {
        if (MigrationJobOptions.parse(job.getOptionsJson()).forgetCredentials()) {
            jdbc.update("""
                    UPDATE migration_source SET auth_token = NULL, credentials_forgotten_at = ?, updated_at = now(),
                           lock_version = lock_version + 1
                     WHERE job_id = ? AND auth_token IS NOT NULL
                    """, java.sql.Timestamp.from(now), job.getId());
        }
        // 링크 정리 + 7일 뒤 마크다운 산출물까지 지운다(S-09).
        job.schedulePayloadPurge(now.plus(Duration.ofDays(7)));
        jobs.saveAndFlush(job);
    }

    private void runLinkFixup(long jobId) {
        try {
            linkFixup.run(jobId);
        } catch (RuntimeException exception) {
            log.warn("이관 링크 정리에 실패했다 — 잡 결과는 그대로 둔다: job={}", jobId, exception);
            jobIssues.record(jobId, MigrationIssueSeverity.ERROR,
                    MigrationJobIssueWriter.LINK_FIXUP_FAILED, "job:" + jobId);
        }
        reindexDeferred(jobId);
    }

    /**
     * 색인을 보류한 잡이면 대상 스페이스마다 재색인 한 번(E-2.8, S-50). 링크 정리 성패와 무관하게 부른다 —
     * 안 부르면 옮긴 문서가 검색에 영영 안 잡힌다. 실패는 잡 이슈로 남긴다(관리자가 다시 돌릴 수 있게).
     */
    void reindexDeferred(long jobId) {
        MigrationJob job = jobs.findById(jobId).orElse(null);
        if (job == null || job.getMode() != MigrationJobMode.IMPORT
                || !MigrationJobOptions.parse(job.getOptionsJson()).deferIndexing()) {
            return;
        }
        if (counters.read(jobId).count("PAGE", MigrationItemStatus.COMPLETED) == 0) {
            return; // 위키에 쓴 문서가 없다 — 다시 색인할 것도 없다
        }
        java.util.Set<Long> spaces = new java.util.LinkedHashSet<>();
        if (job.getTargetSpaceId() != null) {
            spaces.add(job.getTargetSpaceId());
        }
        spaces.addAll(jdbc.queryForList(
                "SELECT target_space_id FROM migration_space_mapping WHERE job_id = ? AND target_space_id IS NOT NULL",
                Long.class, jobId));
        for (Long spaceId : spaces) {
            try {
                wiki.reindexSpace(job.getRequestedBy(), spaceId);
            } catch (RuntimeException e) {
                log.warn("마감 재색인 요청 실패: job={} space={}", jobId, spaceId, e);
                jobIssues.record(jobId, MigrationIssueSeverity.ERROR, REINDEX_FAILED, "space:" + spaceId);
            }
        }
    }

    /**
     * 대기 시간. 속도 제한은 Retry-After(없으면 기본값), 부모 대기는 지금까지 기다린 만큼(30초~10분)
     * 늘려 가며 다시 본다 — 부모가 데드레터면 24시간 상한 뒤 handler가 루트로 강등한다.
     */
    private Duration deferDelay(MigrationStageWork work, MigrationStageException failure, Instant now) {
        if (failure.getRetryAfter() != null && !failure.getRetryAfter().isNegative()) {
            return failure.getRetryAfter();
        }
        if (failure.getKind() == MigrationStageException.Kind.THROTTLED) {
            return properties.throttleDefaultWait();
        }
        Duration waited = work.deferredSince() == null ? Duration.ZERO : Duration.between(work.deferredSince(), now);
        if (waited.compareTo(DEFER_MIN) < 0) {
            return DEFER_MIN;
        }
        return waited.compareTo(DEFER_MAX) > 0 ? DEFER_MAX : waited;
    }

    /** 문서 항목의 남은 첨부 행을 닫는다(SKIPPED 또는 DEAD_LETTER). */
    private void closeBlobs(long jobId, long itemId, String status, String reason, Instant now) {
        if ("SKIPPED".equals(status)) {
            jdbc.update("""
                    UPDATE migration_blob SET status = 'SKIPPED', skip_reason = ?, claimed_by = NULL, claim_token = NULL,
                           lease_expires_at = NULL, updated_at = now(), lock_version = lock_version + 1
                     WHERE job_id = ? AND item_id = ? AND status IN ('PENDING', 'RETRY_WAIT', 'DEFERRED', 'RUNNING')
                    """, reason, jobId, itemId);
            return;
        }
        jdbc.update("""
                UPDATE migration_blob SET status = 'DEAD_LETTER', last_error_code = ?, dead_lettered_at = ?,
                       claimed_by = NULL, claim_token = NULL, lease_expires_at = NULL, updated_at = now(),
                       lock_version = lock_version + 1
                 WHERE job_id = ? AND item_id = ? AND status IN ('PENDING', 'RETRY_WAIT', 'DEFERRED', 'RUNNING')
                """, reason, java.sql.Timestamp.from(now), jobId, itemId);
    }

    private static void afterCommit(Runnable task) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            task.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                task.run();
            }
        });
    }

    private void discarded(MigrationStageWork work) {
        log.warn("유효하지 않은 점유의 결과를 버린다: job={}, item={}, stage={}",
                work.jobId(), work.itemId(), work.stage());
    }

    /**
     * DRY_RUN은 대상 페이지를 만들지 않으므로 object map도 남기지 않는다.
     */
    private void upsertObjectMapping(MigrationStageWork work, Long targetPageId) {
        if (work.mode() != MigrationJobMode.IMPORT || targetPageId == null) {
            return;
        }
        try {
            objectMappings.upsert(work.provider(), work.sourceInstanceId(), work.externalObjectId(),
                    work.sourceVersion(), work.sourceChecksum(), targetPageId, work.jobId());
        } catch (DataIntegrityViolationException e) {
            objectMappings.upsert(work.provider(), work.sourceInstanceId(), work.externalObjectId(),
                    work.sourceVersion(), work.sourceChecksum(), targetPageId, work.jobId());
        }
    }

    private Optional<MigrationStageWork> workFor(long itemId, String claimToken) {
        List<ClaimedItem> rows = jdbc.query("""
                SELECT job_id, id, claim_token, stage, external_object_id, source_version, source_checksum,
                       payload_ref, target_page_id, sibling_order, retry_count, deferred_since, lease_expires_at
                  FROM migration_item WHERE id = ?
                """, (rs, n) -> new ClaimedItem(rs.getLong("job_id"), rs.getLong("id"), claimToken,
                MigrationStage.valueOf(rs.getString("stage")), rs.getString("external_object_id"),
                rs.getString("source_version"), rs.getString("source_checksum"), rs.getString("payload_ref"),
                rs.getObject("target_page_id", Long.class), rs.getObject("sibling_order", Integer.class),
                rs.getInt("retry_count"), null, null), itemId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        ClaimedItem item = rows.get(0);
        return jobs.findById(item.jobId()).map(job -> toWork(job, item));
    }

    private MigrationStageWork toWork(MigrationJob job, ClaimedItem item) {
        return new MigrationStageWork(job.getId(), item.id(), item.claimToken(), job.getProvider(),
                job.getSourceInstanceId(), job.getMode(), job.getTargetSpaceId(), job.getRequestedBy(),
                item.stage(), item.externalObjectId(), item.sourceVersion(), item.sourceChecksum(),
                item.payloadRef(), item.targetPageId(), item.siblingOrder(), item.retryCount() + 1,
                item.deferredSince(),
                item.leaseExpiresAt() == null ? null : item.leaseExpiresAt().minus(properties.lease()));
    }
}
