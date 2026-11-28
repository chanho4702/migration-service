package com.platform.migrationservice.migration;

import com.platform.common.error.ConflictException;
import com.platform.migrationservice.migration.dto.MigrationBlobRetryRequest;
import com.platform.migrationservice.migration.dto.MigrationBlobRetryResponse;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 데드레터 첨부 되살리기({@code POST /{id}/blobs/retry}, 60 P2). 첨부만 실패하고 문서는 끝난 경우의 복구 경로다.
 *
 * <p>처리: 대상 blob을 id 키셋 배치로 훑어 PENDING·시도 0으로 되돌리고, 그 첨부가 속한 문서 항목을 배치마다 한 번만
 * <b>EXTRACT부터</b> 다시 넣는다. EXTRACT인 이유 — 끝난 문서의 단계 산출물(스냅샷·IR·manifest)은 DONE 때 지워져
 * MEDIA_COPY·RESOLVE로는 재진입할 수 없다. 다시 돌아도 비용은 원본 문서 한 번 읽기다: 끝난 첨부는 blob 원장이
 * 기억해 다시 받지도 올리지도 않고(포트 멱등), 문서 쓰기는 import key 멱등이라 리비전이 늘지 않으며, 본문은
 * 되살린 첨부 참조를 담아 한 번 고쳐진다.
 *
 * <p>공급자 handler는 "원본도 그대로고 대상도 살아 있으면 손대지 않는다"(object map 지문 대조)로 재처리를 건너뛴다.
 * DC handler는 그 판정에서 열린 첨부({@code BlobLedger.hasOpen})가 있으면 문서는 그대로 두고 첨부·본문 참조만
 * 처리한다(새 리비전 없음). 아직 그 계약을 따르지 않는 공급자(노션·아카이브 — 각 브랜치가 맞출 때까지)는 대상
 * 문서의 object map 지문을 무효값(0×64)으로 바꿔 전체 재이관 경로로 보낸다 — 첨부는 옮겨지지만 "재이관" 리비전이
 * 하나 생긴다. 건너뛰기 경로가 열린 첨부를 SKIPPED로 닫아 버리는 것보다 낫다(조용한 손실 방지).
 *
 * <p>규모: 대상이 {@code async-threshold}(기본 10,000)를 넘으면 202로 돌려주고 백그라운드에서 같은 배치를 돈다.
 * 배치마다 자기 트랜잭션이고, 끝난 잡이면 그 배치에서 다시 연다(중간에 마감돼도 다음 배치가 다시 연다).
 * 문서 항목은 끝난 것(COMPLETED)만 — 처리 중이거나 데드레터인 문서는 건드리지 않는다(데드레터 문서는 /items/retry).
 */
@Service
@Slf4j
public class MigrationBlobRetryService {

    static final String INVALIDATED_CHECKSUM = "0".repeat(64);
    /**
     * 되살릴 수 있는 문서 상태 — 끝난 문서, 또는 이미 원본부터 다시 돌도록 넣어 둔 문서(같은 문서의 첨부가 앞 배치에서
     * 그 문서를 되돌렸을 수 있다 — 그 첨부들도 같은 재처리에 태운다).
     */
    /** 열린 첨부가 있으면 문서를 다시 쓰지 않고 첨부만 처리하는 공급자(BlobLedger.hasOpen 계약). */
    static final java.util.Set<MigrationProvider> ATTACHMENT_ONLY = java.util.EnumSet.of(MigrationProvider.CONFLUENCE_DC,
            // 아카이브는 RESOLVE·VERIFY를 DC handler에 위임하고 MEDIA_COPY가 hasOpen을 본다 — 같은 계약이다(BE3).
            MigrationProvider.CONFLUENCE_ARCHIVE,
            // 노션 두 공급자도 unchanged + hasOpen이면 첨부만 처리한다(BE4).
            MigrationProvider.NOTION, MigrationProvider.NOTION_EXPORT);

    private static final String ITEM_OPEN = "(i.status = 'COMPLETED' OR (i.status = 'PENDING' AND i.stage = 'EXTRACT'))";

    private final MigrationJobService jobService;
    private final MigrationJobRepository jobs;
    private final MigrationSourceRepository sources;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final com.platform.migrationservice.migration.worker.MigrationFinalizer finalizer;
    private final int batchSize;
    private final long asyncThreshold;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "migration-blob-retry");
        thread.setDaemon(true);
        return thread;
    });

    public MigrationBlobRetryService(MigrationJobService jobService, MigrationJobRepository jobs,
                                     MigrationSourceRepository sources, JdbcTemplate jdbc,
                                     PlatformTransactionManager transactionManager,
                                     com.platform.migrationservice.migration.worker.MigrationFinalizer finalizer,
                                     @Value("${platform.migration.blob-retry.batch-size:1000}") int batchSize,
                                     @Value("${platform.migration.blob-retry.async-threshold:10000}") long asyncThreshold) {
        this.jobService = jobService;
        this.jobs = jobs;
        this.sources = sources;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
        this.finalizer = finalizer;
        this.batchSize = Math.max(1, batchSize);
        this.asyncThreshold = Math.max(1, asyncThreshold);
    }

    public MigrationBlobRetryResponse retry(long userId, long jobId, MigrationBlobRetryRequest request) {
        MigrationJob job = jobService.requireJobAccess(userId, jobId);
        finalizer.requireNotFinalizing(jobId);
        boolean all = Boolean.TRUE.equals(request.all());
        boolean byIds = request.ids() != null && !request.ids().isEmpty();
        boolean byCode = request.errorCode() != null && !request.errorCode().isBlank();
        if (!all && !byIds && !byCode) {
            throw new IllegalArgumentException("재시도할 첨부(ids)·전체(all)·오류 코드(errorCode) 중 하나를 지정하세요");
        }
        if (job.getStatus() == MigrationJobStatus.PENDING || job.getStatus() == MigrationJobStatus.CANCELLED) {
            throw new ConflictException("이 작업은 재시도할 수 없습니다: " + job.getStatus());
        }
        if (needsSecret(job.getProvider())
                && sources.findById(jobId).map(MigrationSource::getAuthToken).orElse(null) == null) {
            throw new ConflictException("원본 자격증명을 파기한 작업입니다 — 먼저 원본 자격증명을 다시 넣으세요");
        }
        Selector selector = new Selector(byIds ? request.ids().toArray(new Long[0]) : null,
                byCode ? request.errorCode().trim() : null);
        long estimated = count(jobId, selector);
        String audit = "ids=" + (byIds ? request.ids().size() : 0) + ",all=" + all
                + ",errorCode=" + (byCode ? selector.code() : "");
        if (estimated > asyncThreshold) {
            log.info("event=migration.retry kind=blobs actor={} jobId={} selector={} estimated={} mode=async",
                    userId, jobId, audit, estimated);
            executor.execute(() -> {
                try {
                    Result result = process(jobId, selector);
                    log.info("event=migration.retry kind=blobs actor={} jobId={} selector={} affectedBlobs={} "
                            + "affectedItems={} mode=async-done", userId, jobId, audit, result.blobs(), result.items());
                } catch (RuntimeException e) {
                    log.error("첨부 재시도 백그라운드 실패: job={}", jobId, e);
                }
            });
            return new MigrationBlobRetryResponse(true, estimated, 0, 0, job.getStatus().name());
        }
        Result result = process(jobId, selector);
        log.info("event=migration.retry kind=blobs actor={} jobId={} selector={} affectedBlobs={} affectedItems={}",
                userId, jobId, audit, result.blobs(), result.items());
        String status = jobs.findById(jobId).map(j -> j.getStatus().name()).orElse(job.getStatus().name());
        return new MigrationBlobRetryResponse(false, estimated, result.blobs(), result.items(), status);
    }

    record Selector(Long[] ids, String code) {
    }

    record Result(long blobs, long items) {
    }

    private record Row(long blobId, long itemId) {
    }

    Result process(long jobId, Selector selector) {
        long after = 0;
        long blobs = 0;
        Set<Long> items = new HashSet<>();
        while (true) {
            List<Row> batch = next(jobId, selector, after);
            if (batch.isEmpty()) {
                break;
            }
            after = batch.get(batch.size() - 1).blobId();
            Integer touched = tx.execute(status -> apply(jobId, batch, items));
            blobs += touched == null ? 0 : touched;
        }
        return new Result(blobs, items.size());
    }

    /** 배치 하나 — blob 되돌리기, 문서 항목 EXTRACT로, object map 지문 무효화, 끝난 잡 다시 열기. */
    private int apply(long jobId, List<Row> batch, Set<Long> touchedItems) {
        Long[] blobIds = batch.stream().map(Row::blobId).toArray(Long[]::new);
        Long[] itemIds = new LinkedHashSet<>(batch.stream().map(Row::itemId).toList()).toArray(new Long[0]);
        int blobs = jdbc.execute((Connection con) -> {
            try (PreparedStatement ps = con.prepareStatement("""
                    UPDATE migration_blob SET status = 'PENDING', ready_at = 'epoch', retry_count = 0,
                           session_attempts = 0, dead_lettered_at = NULL, last_error_code = NULL, updated_at = now(),
                           lock_version = lock_version + 1
                     WHERE job_id = ? AND id = ANY(?) AND status = 'DEAD_LETTER'
                    """)) {
                ps.setLong(1, jobId);
                ps.setArray(2, con.createArrayOf("bigint", blobIds));
                return ps.executeUpdate();
            }
        });
        List<Long> reopened = jdbc.execute((Connection con) -> {
            try (PreparedStatement ps = con.prepareStatement("""
                    UPDATE migration_item SET stage = 'EXTRACT', lane = 'META', status = 'PENDING', ready_at = 'epoch',
                           retry_count = 0, dead_lettered_at = NULL, deferred_since = NULL, updated_at = now(),
                           lock_version = lock_version + 1
                     WHERE job_id = ? AND id = ANY(?) AND status = 'COMPLETED'
                    RETURNING id, target_page_id
                    """)) {
                ps.setLong(1, jobId);
                ps.setArray(2, con.createArrayOf("bigint", itemIds));
                List<Long> pages = new ArrayList<>();
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) {
                        touchedItems.add(rs.getLong(1));
                        long page = rs.getLong(2);
                        if (!rs.wasNull()) {
                            pages.add(page);
                        }
                    }
                }
                return pages;
            }
        });
        if (reopened != null && !reopened.isEmpty() && !ATTACHMENT_ONLY.contains(providerOf(jobId))) {
            jdbc.execute((Connection con) -> {
                try (PreparedStatement ps = con.prepareStatement("""
                        UPDATE migration_object_map SET source_checksum = ?, updated_at = now(),
                               lock_version = lock_version + 1
                         WHERE last_job_id = ? AND target_page_id = ANY(?)
                        """)) {
                    ps.setString(1, INVALIDATED_CHECKSUM);
                    ps.setLong(2, jobId);
                    ps.setArray(3, con.createArrayOf("bigint", reopened.toArray()));
                    return ps.executeUpdate();
                }
            });
        }
        MigrationJob job = jobs.findByIdForUpdate(jobId).orElseThrow();
        if (job.getStatus().isTerminal() && job.getStatus() != MigrationJobStatus.CANCELLED && blobs > 0) {
            job.reopen();
            jobs.saveAndFlush(job);
        }
        return blobs;
    }

    /** 다음 배치 — 끝난 문서에 매달린 데드레터 첨부만(진행 중·데드레터 문서는 제외). */
    private List<Row> next(long jobId, Selector selector, long after) {
        return jdbc.execute((Connection con) -> {
            StringBuilder sql = new StringBuilder("""
                    SELECT b.id, b.item_id FROM migration_blob b
                      JOIN migration_item i ON i.job_id = b.job_id AND i.id = b.item_id
                     WHERE b.job_id = ? AND b.status = 'DEAD_LETTER' AND b.id > ? AND %s
                    """.formatted(ITEM_OPEN));
            if (selector.ids() != null) {
                sql.append(" AND b.id = ANY(?)");
            }
            if (selector.code() != null) {
                sql.append(" AND b.last_error_code = ?");
            }
            sql.append(" ORDER BY b.id LIMIT ?");
            try (PreparedStatement ps = con.prepareStatement(sql.toString())) {
                int i = 1;
                ps.setLong(i++, jobId);
                ps.setLong(i++, after);
                if (selector.ids() != null) {
                    ps.setArray(i++, con.createArrayOf("bigint", selector.ids()));
                }
                if (selector.code() != null) {
                    ps.setString(i++, selector.code());
                }
                ps.setInt(i, batchSize);
                List<Row> rows = new ArrayList<>();
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(new Row(rs.getLong(1), rs.getLong(2)));
                    }
                }
                return rows;
            }
        });
    }

    private long count(long jobId, Selector selector) {
        Long n = jdbc.execute((Connection con) -> {
            StringBuilder sql = new StringBuilder("""
                    SELECT count(*) FROM migration_blob b
                      JOIN migration_item i ON i.job_id = b.job_id AND i.id = b.item_id
                     WHERE b.job_id = ? AND b.status = 'DEAD_LETTER' AND %s
                    """.formatted(ITEM_OPEN));
            if (selector.ids() != null) {
                sql.append(" AND b.id = ANY(?)");
            }
            if (selector.code() != null) {
                sql.append(" AND b.last_error_code = ?");
            }
            try (PreparedStatement ps = con.prepareStatement(sql.toString())) {
                int i = 1;
                ps.setLong(i++, jobId);
                if (selector.ids() != null) {
                    ps.setArray(i++, con.createArrayOf("bigint", selector.ids()));
                }
                if (selector.code() != null) {
                    ps.setString(i, selector.code());
                }
                try (var rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });
        return n == null ? 0 : n;
    }

    private MigrationProvider providerOf(long jobId) {
        return jobs.findById(jobId).orElseThrow().getProvider();
    }

    private static boolean needsSecret(MigrationProvider provider) {
        return provider == MigrationProvider.CONFLUENCE_DC || provider == MigrationProvider.NOTION;
    }

    @jakarta.annotation.PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
