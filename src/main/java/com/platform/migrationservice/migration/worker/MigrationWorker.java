package com.platform.migrationservice.migration.worker;

import com.platform.migrationservice.migration.ledger.LeaseHeartbeat;
import com.platform.migrationservice.wiki.ImportRequestContext;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 점유 → stage 실행 → 결과 기록을 잇는 실행기. 이 클래스에는 트랜잭션이 없다 — stage handler가
 * 외부 API를 호출하는 동안 트랜잭션을 열어두면 커넥션 풀과 lease가 함께 말라붙는다.
 *
 * <p>운영 풀({@link MigrationWorkerPools})은 {@link #process}를, 테스트·수동 drain은 {@link #processOne}을 쓴다.
 * 처리 중에는 {@link LeaseHeartbeat}가 lease를 연장한다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class MigrationWorker {

    /** stage handler가 던진 예상 밖 예외에 붙이는 코드. 재시도 대상으로 본다. */
    public static final String UNEXPECTED_FAILURE = "STAGE_UNEXPECTED_FAILURE";

    /** 하트비트가 점유를 잃었다고 알려 와 작업을 멈췄다. 결과는 펜싱이 어차피 버린다. */
    public static final String LEASE_LOST = "WORKER_LEASE_LOST";

    private final MigrationWorkerService worker;
    private final MigrationStageHandlerRegistry handlers;
    private final MigrationJobRepository jobs;
    private final MigrationWorkerProperties properties;
    private final LeaseHeartbeat heartbeat;
    private final JobOptionsCache options;
    private final MigrationFinalizer finalizer;

    /** RUNNING job을 훑어 한 tick 분량을 처리한다(동기). 처리한 item 수를 돌려준다. */
    public int runOnce(Supplier<Instant> clock) {
        worker.reclaimExpiredLeases(clock.get());
        List<MigrationJob> running = jobs.findByStatusOrderByCreatedAtAscIdAsc(MigrationJobStatus.RUNNING);
        int processed = 0;
        for (MigrationJob job : running) {
            processed += drain(job.getId(), properties.batchSize(), clock);
        }
        return processed;
    }

    /** 한 job에서 최대 maxItems개를 처리한다. 끝에 마감 판정을 한다. */
    public int drain(long jobId, int maxItems, Supplier<Instant> clock) {
        int processed = 0;
        while (processed < maxItems) {
            if (!processOne(jobId, clock)) {
                break;
            }
            processed++;
        }
        worker.finalizeJobIfDrained(jobId, clock.get());
        // 마무리 단계(링크 정리·대조·재색인)도 지금 스레드에서 준비된 만큼 — 운영에서는 정비 루프가 같은 일을 한다.
        finalizer.drive(jobId, clock);
        return processed;
    }

    /** item 하나를 처리한다. 집을 item이 없으면 false. */
    public boolean processOne(long jobId, Supplier<Instant> clock) {
        Optional<MigrationStageWork> claimed = worker.claimNext(jobId, clock.get());
        if (claimed.isEmpty()) {
            return false;
        }
        process(claimed.get(), clock);
        return true;
    }

    /** 점유한 작업 하나를 실행하고 결과를 기록한다. */
    public void process(MigrationStageWork work, Supplier<Instant> clock) {
        MDC.put("migrationJob", String.valueOf(work.jobId()));
        MDC.put("migrationItem", String.valueOf(work.itemId()));
        // 색인 보류(E-2.0): 이 항목의 위키 쓰기는 색인 이벤트를 내지 않고, 잡 마감에 스페이스 재색인 한 번.
        ImportRequestContext.deferIndexing(!work.dryRun() && options.get(work.jobId()).deferIndexing());
        // blob 원장 변경을 이 항목의 점유에 묶는다(64 #5) — 점유를 잃으면 늦은 blob 쓰기가 0건으로 멈춘다.
        com.platform.migrationservice.migration.blob.BlobFence.set(work.jobId(), work.itemId(), work.claimToken());
        try (LeaseHeartbeat.Lease lease = heartbeat.hold("migration_item", work.jobId(), work.itemId(),
                work.claimToken())) {
            try {
                MigrationStageHandler handler = handlers.require(work.provider(), work.stage());
                MigrationStageOutcome outcome = handler.handle(work);
                if (lease.isLost()) {
                    log.warn("lease를 잃은 작업의 결과를 버린다: job={}, item={}", work.jobId(), work.itemId());
                    return;
                }
                worker.recordSuccess(work, outcome, clock.get());
            } catch (MigrationStageException e) {
                log.warn("migration stage 실패: job={}, item={}, stage={}, code={}, kind={}",
                        work.jobId(), work.itemId(), work.stage(), e.getCode(), e.getKind());
                if (!lease.isLost()) {
                    worker.recordFailure(work, e, clock.get());
                }
            } catch (RuntimeException e) {
                if (lease.isLost()) {
                    log.warn("lease를 잃어 멈춘 작업: job={}, item={}", work.jobId(), work.itemId());
                    return;
                }
                log.error("migration stage 예외: job={}, item={}, stage={}",
                        work.jobId(), work.itemId(), work.stage(), e);
                worker.recordFailure(work, MigrationStageException.retryable(UNEXPECTED_FAILURE), clock.get());
            }
        } finally {
            ImportRequestContext.clear();
            com.platform.migrationservice.migration.blob.BlobFence.clear();
            MDC.remove("migrationJob");
            MDC.remove("migrationItem");
        }
    }
}
