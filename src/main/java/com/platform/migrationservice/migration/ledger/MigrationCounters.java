package com.platform.migrationservice.migration.ledger;

import com.platform.migrationservice.migration.model.MigrationItemStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 진행 집계 읽기. migration_job_counter의 shard를 합친다 — 잡당 수십 행이라 항목 수와 무관하게 가볍다
 * (상태 API·관리 화면 폴링·잡 마감 판정이 전부 이것만 읽는다, S-13·S-14).
 */
@Component
@RequiredArgsConstructor
public class MigrationCounters {

    private final JdbcTemplate jdbc;

    public Snapshot read(long jobId) {
        List<Row> rows = jdbc.query("""
                SELECT kind, stage, status, sum(n) AS n, sum(bytes) AS bytes
                  FROM migration_job_counter WHERE job_id = ?
                 GROUP BY kind, stage, status
                HAVING sum(n) <> 0 OR sum(bytes) <> 0
                 ORDER BY kind, stage, status
                """, (rs, i) -> new Row(rs.getString("kind"), rs.getString("stage"),
                MigrationItemStatus.valueOf(rs.getString("status")), rs.getLong("n"), rs.getLong("bytes")), jobId);
        return new Snapshot(rows);
    }

    public record Row(String kind, String stage, MigrationItemStatus status, long n, long bytes) {
    }

    public record Snapshot(List<Row> rows) {

        public long total(String kind) {
            return rows.stream().filter(r -> r.kind().equals(kind)).mapToLong(Row::n).sum();
        }

        public long count(String kind, MigrationItemStatus status) {
            return rows.stream().filter(r -> r.kind().equals(kind) && r.status() == status).mapToLong(Row::n).sum();
        }

        public long active() {
            return rows.stream().filter(r -> r.status().isActive()).mapToLong(Row::n).sum();
        }

        public long active(String kind) {
            return rows.stream().filter(r -> r.kind().equals(kind) && r.status().isActive()).mapToLong(Row::n).sum();
        }

        public long countStage(String kind, String stage, MigrationItemStatus status) {
            return rows.stream().filter(r -> r.kind().equals(kind) && r.stage().equals(stage)
                    && (status == null || r.status() == status)).mapToLong(Row::n).sum();
        }

        public long bytes(String kind, MigrationItemStatus status) {
            return rows.stream().filter(r -> r.kind().equals(kind) && (status == null || r.status() == status))
                    .mapToLong(Row::bytes).sum();
        }

        public List<Row> of(String kind) {
            List<Row> filtered = new ArrayList<>();
            for (Row row : rows) {
                if (row.kind().equals(kind)) {
                    filtered.add(row);
                }
            }
            return filtered;
        }
    }
}
