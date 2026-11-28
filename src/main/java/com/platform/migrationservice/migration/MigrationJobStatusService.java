package com.platform.migrationservice.migration;

import com.platform.migrationservice.migration.dto.MigrationBlobPageResponse;
import com.platform.migrationservice.migration.dto.MigrationBlobResponse;
import com.platform.migrationservice.migration.dto.MigrationIssuesResponse;
import com.platform.migrationservice.migration.dto.MigrationJobStatusResponse;
import com.platform.migrationservice.migration.ledger.MigrationCounters;
import com.platform.migrationservice.migration.ledger.MigrationProgressSampler;
import com.platform.migrationservice.migration.model.MigrationIssueSeverity;
import com.platform.migrationservice.migration.model.MigrationItemStatus;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.ratelimit.SourceRateLimiter;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.staging.StagingVolume;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 폴링·관리 화면용 읽기(E-1 status·issues·blobs). 항목 테이블을 GROUP BY로 훑지 않는다 — 집계 테이블·
 * 진행 스냅샷·키셋만 쓴다(감사 S-13·S-16·S-18).
 */
@Service
@RequiredArgsConstructor
public class MigrationJobStatusService {

    public static final int MAX_PAGE = 500;

    private final MigrationJobService jobs;
    private final MigrationCounters counters;
    private final MigrationProgressSampler progress;
    private final SourceRateLimiter rateLimiter;
    private final MigrationSourceRepository sources;
    private final StagingVolume staging;
    private final JdbcTemplate jdbc;
    private final com.platform.migrationservice.migration.worker.MigrationFinalizer finalizer;

    public MigrationJobStatusResponse status(long userId, long jobId) {
        MigrationJob job = jobs.requireJobAccess(userId, jobId);
        MigrationCounters.Snapshot snapshot = counters.read(jobId);
        Map<String, Object> discovery = jdbc.queryForMap("""
                SELECT discovery_state, discovery_error, discovery_started_at, discovery_finished_at
                  FROM migration_job WHERE id = ?
                """, jobId);
        long discovered = snapshot.total("PAGE");

        MigrationJobStatusResponse.Throttle throttle = null;
        if (job.getProvider() == MigrationProvider.CONFLUENCE_DC) {
            String ref = sources.findById(jobId)
                    .filter(source -> source.getBaseUrl() != null)
                    .map(source -> "dc:" + source.getBaseUrl())
                    .orElse(null);
            if (ref != null) {
                throttle = new MigrationJobStatusResponse.Throttle(ref, rateLimiter.pausedUntil(ref),
                        rateLimiter.rateFactor(ref));
            }
        }
        StagingVolume.Usage usage = staging.usage();
        boolean acceptingBytes = staging.acceptsBytes();
        String pausedReason = null;
        if (job.getStatus() == MigrationJobStatus.PAUSED) {
            pausedReason = "ADMIN";
        } else if (job.getStatus() == MigrationJobStatus.RUNNING) {
            if (throttle != null && throttle.pausedUntil() != null) {
                pausedReason = "RATE_LIMIT";
            } else if (!acceptingBytes) {
                pausedReason = "CAPACITY";
            }
        }
        MigrationProgressSampler.Sample sample = progress.latest(jobId);
        MigrationJobStatusResponse.Progress progressView = sample == null ? null
                : new MigrationJobStatusResponse.Progress(sample.sampledAt(), sample.itemsDone(), sample.itemsTotal(),
                        sample.bytesDone(), sample.bytesTotal(), sample.itemsRateShort(), sample.itemsRateLong(),
                        sample.bytesRateShort(), sample.bytesRateLong(), sample.etaSeconds());
        Map<String, Long> issueTotals = new LinkedHashMap<>();
        jdbc.query("""
                SELECT severity, COALESCE(sum(rows + overflow), 0) AS n FROM migration_issue_counter
                 WHERE job_id = ? GROUP BY severity
                """, rs -> {
            issueTotals.put(rs.getString("severity"), rs.getLong("n"));
        }, jobId);
        com.platform.migrationservice.migration.worker.MigrationFinalizer.State finalizeState = finalizer.state(jobId);
        return new MigrationJobStatusResponse(job.getId(), job.getProvider(), job.getStatus(), pausedReason,
                new MigrationJobStatusResponse.Discovery((String) discovery.get("discovery_state"),
                        (String) discovery.get("discovery_error"), instant(discovery.get("discovery_started_at")),
                        instant(discovery.get("discovery_finished_at")), discovered),
                kind(snapshot, "PAGE"), kind(snapshot, "BLOB"), progressView, throttle,
                new MigrationJobStatusResponse.Staging(usage.usedBytes(), usage.limitBytes(), usage.freeBytes(),
                        usage.totalBytes(), acceptingBytes),
                new MigrationJobStatusResponse.Issues(issueTotals.getOrDefault("ERROR", 0L),
                        issueTotals.getOrDefault("WARNING", 0L), issueTotals.getOrDefault("INFO", 0L)),
                job.getStartedAt(), job.getCompletedAt(), finalizeState.phase(), finalizeState.intendedStatus());
    }

    public MigrationIssuesResponse issues(long userId, long jobId, String code, Long after, int limit) {
        jobs.requireJobAccess(userId, jobId);
        List<MigrationIssuesResponse.Summary> summary = jdbc.query("""
                SELECT severity, code, rows, occurrences, overflow FROM migration_issue_counter
                 WHERE job_id = ? AND (rows <> 0 OR overflow <> 0)
                 ORDER BY CASE severity WHEN 'ERROR' THEN 0 WHEN 'WARNING' THEN 1 ELSE 2 END, code
                """, (rs, n) -> new MigrationIssuesResponse.Summary(MigrationIssueSeverity.valueOf(rs.getString(1)),
                rs.getString(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(3) + rs.getLong(5)), jobId);
        int size = Math.max(1, Math.min(limit, MAX_PAGE));
        long cursor = after == null ? 0 : after;
        List<MigrationIssuesResponse.Sample> samples = code == null
                ? jdbc.query("""
                    SELECT id, item_id, severity, code, source_path, occurrence_count, created_at FROM migration_issue
                     WHERE job_id = ? AND id > ? ORDER BY id LIMIT ?
                    """, (rs, n) -> sample(rs), jobId, cursor, size)
                : jdbc.query("""
                    SELECT id, item_id, severity, code, source_path, occurrence_count, created_at FROM migration_issue
                     WHERE job_id = ? AND code = ? AND id > ? ORDER BY id LIMIT ?
                    """, (rs, n) -> sample(rs), jobId, code, cursor, size);
        Long next = samples.size() == size ? samples.get(samples.size() - 1).id() : null;
        return new MigrationIssuesResponse(summary, samples, next);
    }

    public MigrationBlobPageResponse blobs(long userId, long jobId, MigrationItemStatus status, Long after, int limit) {
        jobs.requireJobAccess(userId, jobId);
        int size = Math.max(1, Math.min(limit, MAX_PAGE));
        long cursor = after == null ? 0 : after;
        String sql = """
                SELECT id, item_id, filename, media_type, declared_size, transferred_bytes, stage, status, retry_count,
                       ready_at, target_attachment_id, last_error_code
                  FROM migration_blob WHERE job_id = ? AND id > ? %s ORDER BY id LIMIT ?
                """.formatted(status == null ? "" : "AND status = ?");
        List<Object> args = new ArrayList<>(List.of(jobId, cursor));
        if (status != null) {
            args.add(status.name());
        }
        args.add(size);
        List<MigrationBlobResponse> rows = jdbc.query(sql, (rs, n) -> {
            MigrationItemStatus st = MigrationItemStatus.valueOf(rs.getString("status"));
            Instant ready = instant(rs.getTimestamp("ready_at"));
            return new MigrationBlobResponse(rs.getLong("id"), rs.getLong("item_id"), rs.getString("filename"),
                    rs.getString("media_type"), rs.getObject("declared_size", Long.class),
                    rs.getLong("transferred_bytes"), rs.getString("stage"), st, rs.getInt("retry_count"),
                    st == MigrationItemStatus.RETRY_WAIT || st == MigrationItemStatus.DEFERRED ? ready : null,
                    rs.getObject("target_attachment_id", Long.class), rs.getString("last_error_code"));
        }, args.toArray());
        MigrationCounters.Snapshot snapshot = counters.read(jobId);
        long total = status == null ? snapshot.total("BLOB") : snapshot.count("BLOB", status);
        Long next = rows.size() == size ? rows.get(rows.size() - 1).id() : null;
        return new MigrationBlobPageResponse(rows, size, total, next);
    }

    private static MigrationJobStatusResponse.Kind kind(MigrationCounters.Snapshot snapshot, String kind) {
        Map<String, Long> byStatus = new LinkedHashMap<>();
        Map<String, Long> byStage = new LinkedHashMap<>();
        for (MigrationCounters.Row row : snapshot.of(kind)) {
            byStatus.merge(row.status().name(), row.n(), Long::sum);
            byStage.merge(row.stage(), row.n(), Long::sum);
        }
        byStatus.values().removeIf(v -> v == 0);
        byStage.values().removeIf(v -> v == 0);
        return new MigrationJobStatusResponse.Kind(snapshot.total(kind), byStatus, byStage,
                snapshot.bytes(kind, null), snapshot.bytes(kind, MigrationItemStatus.COMPLETED));
    }

    private static MigrationIssuesResponse.Sample sample(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new MigrationIssuesResponse.Sample(rs.getLong("id"), rs.getObject("item_id", Long.class),
                MigrationIssueSeverity.valueOf(rs.getString("severity")), rs.getString("code"),
                rs.getString("source_path"), rs.getInt("occurrence_count"), instant(rs.getTimestamp("created_at")));
    }

    private static Instant instant(Object value) {
        return value instanceof Timestamp ts ? ts.toInstant() : null;
    }

}
