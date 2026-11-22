package com.platform.migrationservice.migration.ledger;

import com.platform.migrationservice.migration.model.MigrationItemStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 진행 스냅샷(1분, 10_planner_spec §C-2·C-7). 처리율은 단기(α=0.3, 약 3분)·장기(α=0.05, 약 20분) EWMA다.
 * ETA는 상태 API가 최신 스냅샷에서 계산한다 — "남은 바이트 ÷ 바이트율"과 "남은 항목 ÷ 항목율" 중 느린 쪽.
 */
@Component
@RequiredArgsConstructor
public class MigrationProgressSampler {

    private static final double SHORT = 0.3;
    private static final double LONG = 0.05;

    private final JdbcTemplate jdbc;
    private final MigrationCounters counters;

    public void sampleRunning(Instant now) {
        for (Long jobId : jdbc.queryForList("SELECT id FROM migration_job WHERE status = 'RUNNING'", Long.class)) {
            sample(jobId, now);
        }
    }

    public Sample sample(long jobId, Instant now) {
        MigrationCounters.Snapshot snapshot = counters.read(jobId);
        long itemsTotal = snapshot.total("PAGE") + snapshot.total("BLOB");
        long itemsDone = done(snapshot, "PAGE") + done(snapshot, "BLOB");
        long bytesTotal = snapshot.bytes("BLOB", null);
        long bytesDone = snapshot.bytes("BLOB", MigrationItemStatus.COMPLETED);
        Sample previous = latest(jobId);
        double itemsShort = 0;
        double itemsLong = 0;
        double bytesShort = 0;
        double bytesLong = 0;
        if (previous != null) {
            double seconds = Math.max(1, Duration.between(previous.sampledAt(), now).toMillis() / 1000.0);
            double itemRate = Math.max(0, (itemsDone - previous.itemsDone()) / seconds);
            double byteRate = Math.max(0, (bytesDone - previous.bytesDone()) / seconds);
            itemsShort = ewma(previous.itemsRateShort(), itemRate, SHORT);
            itemsLong = ewma(previous.itemsRateLong(), itemRate, LONG);
            bytesShort = ewma(previous.bytesRateShort(), byteRate, SHORT);
            bytesLong = ewma(previous.bytesRateLong(), byteRate, LONG);
        }
        Sample sample = new Sample(now, itemsDone, itemsTotal, bytesDone, bytesTotal, itemsShort, itemsLong,
                bytesShort, bytesLong);
        jdbc.update("""
                INSERT INTO migration_job_progress (job_id, sampled_at, items_done, items_total, bytes_done, bytes_total,
                                                    items_rate_short, items_rate_long, bytes_rate_short, bytes_rate_long)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (job_id, sampled_at) DO NOTHING
                """, jobId, Timestamp.from(now), itemsDone, itemsTotal, bytesDone, bytesTotal, itemsShort, itemsLong,
                bytesShort, bytesLong);
        return sample;
    }

    public Sample latest(long jobId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT * FROM migration_job_progress WHERE job_id = ? ORDER BY sampled_at DESC LIMIT 1
                """, jobId);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> r = rows.get(0);
        return new Sample(((Timestamp) r.get("sampled_at")).toInstant(), num(r, "items_done"), num(r, "items_total"),
                num(r, "bytes_done"), num(r, "bytes_total"), dbl(r, "items_rate_short"), dbl(r, "items_rate_long"),
                dbl(r, "bytes_rate_short"), dbl(r, "bytes_rate_long"));
    }

    private static long done(MigrationCounters.Snapshot snapshot, String kind) {
        return snapshot.count(kind, MigrationItemStatus.COMPLETED) + snapshot.count(kind, MigrationItemStatus.SKIPPED)
                + snapshot.count(kind, MigrationItemStatus.DEAD_LETTER);
    }

    private static double ewma(double previous, double value, double alpha) {
        return previous <= 0 ? value : previous * (1 - alpha) + value * alpha;
    }

    private static long num(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }

    private static double dbl(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).doubleValue();
    }

    public record Sample(Instant sampledAt, long itemsDone, long itemsTotal, long bytesDone, long bytesTotal,
                         double itemsRateShort, double itemsRateLong, double bytesRateShort, double bytesRateLong) {

        /** 남은 시간(초). 처리율을 모르면 null. 바이트·항목 중 느린 쪽. */
        public Long etaSeconds() {
            double itemRate = itemsRateLong > 0 ? itemsRateLong : itemsRateShort;
            double byteRate = bytesRateLong > 0 ? bytesRateLong : bytesRateShort;
            Double byItems = itemRate > 0 ? (itemsTotal - itemsDone) / itemRate : null;
            Double byBytes = byteRate > 0 && bytesTotal > bytesDone ? (bytesTotal - bytesDone) / byteRate : null;
            if (byItems == null && byBytes == null) {
                return null;
            }
            double eta = Math.max(byItems == null ? 0 : byItems, byBytes == null ? 0 : byBytes);
            return (long) Math.ceil(eta);
        }
    }
}
