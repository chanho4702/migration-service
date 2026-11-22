package com.platform.migrationservice.migration.ledger;

import com.platform.migrationservice.migration.model.MigrationItemStatus;
import com.platform.migrationservice.migration.model.MigrationLane;
import com.platform.migrationservice.migration.model.MigrationStage;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 항목 원장의 핫 패스 SQL(10_planner_spec §C-2, 감사 S-11·S-12·S-19·S-30).
 *
 * <ul>
 *   <li><b>배치 claim</b> — {@code UPDATE … FROM (SELECT … FOR UPDATE SKIP LOCKED LIMIT n)}. 잡 행은 잠그지
 *       않는다. 잡 상태는 EXISTS로만 보고, 그 사이 취소가 커밋돼도 결과 반영(펜싱)이 다시 확인한다.</li>
 *   <li><b>펜싱</b> — 모든 결과 반영은 {@code job_id + id + claim_token + status='RUNNING'} 조건 UPDATE다.
 *       lease를 잃은 옛 시도의 결과는 0행으로 끝난다.</li>
 *   <li><b>하트비트</b> — 같은 조건으로 lease만 연장한다. 0행이면 점유를 잃은 것이다.</li>
 * </ul>
 * 상태 문자열은 부분 인덱스 술어와 정확히 같아야 해서 바인드 변수가 아니라 리터럴로 쓴다.
 * 집계(migration_job_counter)는 테이블 트리거가 같은 트랜잭션에서 맞춘다 — 여기서 따로 셀 필요가 없다.
 *
 * <p>호출자가 트랜잭션을 연다(짧게). 이 클래스는 트랜잭션을 만들지 않는다.
 */
@Component
@RequiredArgsConstructor
public class MigrationLedger {

    static final String CLAIMABLE = "('PENDING', 'RETRY_WAIT', 'DEFERRED')";
    private static final String JOB_ACTIVE = "('RUNNING', 'PAUSED')";

    private static final String RETURNING = """
             RETURNING m.job_id, m.id, m.claim_token, m.stage, m.external_object_id, m.source_version,
                       m.source_checksum, m.payload_ref, m.target_page_id, m.sibling_order, m.retry_count,
                       m.deferred_since, m.lease_expires_at
            """;

    private final JdbcTemplate jdbc;

    /** 한 잡의 한 풀(lane)에서 최대 n개를 점유한다. 잡이 RUNNING이 아니면 빈 목록. */
    public List<ClaimedItem> claim(long jobId, MigrationLane lane, int limit, String workerId,
                                   Instant leaseUntil, Instant now) {
        String sql = """
                UPDATE migration_item m
                   SET status = 'RUNNING', claimed_by = ?, claim_token = gen_random_uuid()::text,
                       lease_expires_at = ?, updated_at = ?, lock_version = m.lock_version + 1
                  FROM (SELECT i.job_id, i.id FROM migration_item i
                         WHERE i.job_id = ? AND i.lane = ? AND i.status IN %s AND i.ready_at <= ?
                           AND EXISTS (SELECT 1 FROM migration_job j WHERE j.id = ? AND j.status = 'RUNNING')
                         ORDER BY i.ready_at, i.id
                         LIMIT ? FOR UPDATE SKIP LOCKED) c
                 WHERE m.job_id = c.job_id AND m.id = c.id
                """.formatted(CLAIMABLE) + RETURNING;
        List<ClaimedItem> claimed = jdbc.query(sql, ROW, workerId, ts(leaseUntil), ts(now), jobId, lane.name(),
                ts(now), jobId, limit);
        return sortById(claimed);
    }

    /**
     * 풀 구분 없이 하나(동기 경로 — 테스트·수동 drain). 운영 풀은 {@link #claim}을 쓴다.
     * lane 조건이 없어 claim 인덱스의 앞 열을 못 쓰지만, 한 건이라 상관없다.
     */
    public Optional<ClaimedItem> claimAnyLane(long jobId, String workerId, Instant leaseUntil, Instant now) {
        String sql = """
                UPDATE migration_item m
                   SET status = 'RUNNING', claimed_by = ?, claim_token = gen_random_uuid()::text,
                       lease_expires_at = ?, updated_at = ?, lock_version = m.lock_version + 1
                  FROM (SELECT i.job_id, i.id FROM migration_item i
                         WHERE i.job_id = ? AND i.status IN %s AND i.ready_at <= ?
                           AND EXISTS (SELECT 1 FROM migration_job j WHERE j.id = ? AND j.status = 'RUNNING')
                         ORDER BY i.ready_at, i.id
                         LIMIT 1 FOR UPDATE SKIP LOCKED) c
                 WHERE m.job_id = c.job_id AND m.id = c.id
                """.formatted(CLAIMABLE) + RETURNING;
        return jdbc.query(sql, ROW, workerId, ts(leaseUntil), ts(now), jobId, ts(now), jobId).stream().findFirst();
    }

    /** 단계 성공 — 다음 단계로. 점유를 잃었거나 잡이 끝났으면 0행(결과를 버린다). */
    public Optional<Long> completeStage(long jobId, long itemId, String claimToken, MigrationStage next,
                                        Long targetPageId, Instant now) {
        MigrationItemStatus status = next == MigrationStage.DONE ? MigrationItemStatus.COMPLETED
                : MigrationItemStatus.PENDING;
        List<Long> page = jdbc.query("""
                UPDATE migration_item m
                   SET stage = ?, lane = ?, status = ?, ready_at = 'epoch', deferred_since = NULL,
                       target_page_id = COALESCE(?, m.target_page_id),
                       claimed_by = NULL, claim_token = NULL, lease_expires_at = NULL, updated_at = ?,
                       lock_version = m.lock_version + 1
                 WHERE m.job_id = ? AND m.id = ? AND m.claim_token = ? AND m.status = 'RUNNING'
                   AND EXISTS (SELECT 1 FROM migration_job j WHERE j.id = m.job_id AND j.status IN %s)
                RETURNING COALESCE(m.target_page_id, -1)
                """.formatted(JOB_ACTIVE), (rs, n) -> rs.getLong(1),
                next.name(), MigrationLane.of(next).name(), status.name(), targetPageId, ts(now),
                jobId, itemId, claimToken);
        return page.isEmpty() ? Optional.empty() : Optional.of(page.get(0));
    }

    public boolean scheduleRetry(long jobId, long itemId, String claimToken, String errorCode, Instant readyAt,
                                 Instant now) {
        return jdbc.update("""
                UPDATE migration_item m
                   SET status = 'RETRY_WAIT', retry_count = m.retry_count + 1, last_error_code = ?, ready_at = ?,
                       claimed_by = NULL, claim_token = NULL, lease_expires_at = NULL, updated_at = ?,
                       lock_version = m.lock_version + 1
                 WHERE m.job_id = ? AND m.id = ? AND m.claim_token = ? AND m.status = 'RUNNING'
                   AND EXISTS (SELECT 1 FROM migration_job j WHERE j.id = m.job_id AND j.status IN %s)
                """.formatted(JOB_ACTIVE), errorCode, ts(readyAt), ts(now), jobId, itemId, claimToken) == 1;
    }

    /** 시도 횟수를 소모하지 않는 대기(속도 제한·부모 대기). */
    public boolean defer(long jobId, long itemId, String claimToken, String code, Instant readyAt, Instant now) {
        return jdbc.update("""
                UPDATE migration_item m
                   SET status = 'DEFERRED', last_error_code = ?, ready_at = ?,
                       deferred_since = COALESCE(m.deferred_since, ?),
                       claimed_by = NULL, claim_token = NULL, lease_expires_at = NULL, updated_at = ?,
                       lock_version = m.lock_version + 1
                 WHERE m.job_id = ? AND m.id = ? AND m.claim_token = ? AND m.status = 'RUNNING'
                   AND EXISTS (SELECT 1 FROM migration_job j WHERE j.id = m.job_id AND j.status IN %s)
                """.formatted(JOB_ACTIVE), code, ts(readyAt), ts(now), ts(now), jobId, itemId, claimToken) == 1;
    }

    public boolean deadLetter(long jobId, long itemId, String claimToken, String errorCode, Instant now) {
        return jdbc.update("""
                UPDATE migration_item m
                   SET status = 'DEAD_LETTER', last_error_code = ?, dead_lettered_at = ?,
                       claimed_by = NULL, claim_token = NULL, lease_expires_at = NULL, updated_at = ?,
                       lock_version = m.lock_version + 1
                 WHERE m.job_id = ? AND m.id = ? AND m.claim_token = ? AND m.status = 'RUNNING'
                   AND EXISTS (SELECT 1 FROM migration_job j WHERE j.id = m.job_id AND j.status IN %s)
                """.formatted(JOB_ACTIVE), errorCode, ts(now), ts(now), jobId, itemId, claimToken) == 1;
    }

    /**
     * 점유한 항목들의 lease를 한 문장으로 연장한다. 돌려준 목록에 없는 항목은 점유를 잃었다
     * (다른 노드가 회수했거나 잡이 끝났다) — 호출자가 그 작업을 즉시 멈춘다.
     */
    public List<LeaseKey> extendLeases(String table, List<LeaseKey> held, Instant leaseUntil) {
        if (held.isEmpty()) {
            return List.of();
        }
        Long[] jobIds = held.stream().map(LeaseKey::jobId).toArray(Long[]::new);
        Long[] ids = held.stream().map(LeaseKey::id).toArray(Long[]::new);
        String[] tokens = held.stream().map(LeaseKey::claimToken).toArray(String[]::new);
        requireLedgerTable(table);
        return jdbc.query(con -> {
            var ps = con.prepareStatement("""
                    UPDATE %s m SET lease_expires_at = ?
                      FROM unnest(?::bigint[], ?::bigint[], ?::text[]) AS c(job_id, id, token)
                     WHERE m.job_id = c.job_id AND m.id = c.id AND m.claim_token = c.token AND m.status = 'RUNNING'
                    RETURNING m.job_id, m.id, m.claim_token
                    """.formatted(table));
            ps.setTimestamp(1, ts(leaseUntil));
            ps.setArray(2, con.createArrayOf("bigint", jobIds));
            ps.setArray(3, con.createArrayOf("bigint", ids));
            ps.setArray(4, con.createArrayOf("text", tokens));
            return ps;
        }, (rs, n) -> new LeaseKey(rs.getLong(1), rs.getLong(2), rs.getString(3)));
    }

    /**
     * lease가 만료된 RUNNING 항목을 회수한다. 회수도 한 번의 시도로 센다 — 계속 죽는 노드가 같은
     * 항목을 무한히 되살리지 않게. 상한을 넘기면 데드레터. 데드레터가 된 항목을 돌려준다(이슈 기록용).
     */
    public ReclaimResult reclaimExpired(Instant now, int limit, int maxAttempts, Duration backoff,
                                        Duration backoffMax, String code) {
        List<long[]> rows = jdbc.query("""
                UPDATE migration_item m
                   SET status = CASE WHEN c.retry_count + 1 < ? THEN 'RETRY_WAIT' ELSE 'DEAD_LETTER' END,
                       retry_count = CASE WHEN c.retry_count + 1 < ? THEN m.retry_count + 1 ELSE m.retry_count END,
                       ready_at = CASE WHEN c.retry_count + 1 < ?
                                       THEN ?::timestamptz + LEAST(?::bigint,
                                            ?::bigint * (2 ^ LEAST(c.retry_count, 16))::bigint) * interval '1 millisecond'
                                       ELSE m.ready_at END,
                       dead_lettered_at = CASE WHEN c.retry_count + 1 < ? THEN NULL ELSE ?::timestamptz END,
                       last_error_code = ?, claimed_by = NULL, claim_token = NULL, lease_expires_at = NULL,
                       updated_at = ?, lock_version = m.lock_version + 1
                  FROM (SELECT i.job_id, i.id, i.retry_count FROM migration_item i
                         WHERE i.status = 'RUNNING' AND i.lease_expires_at <= ?
                         ORDER BY i.lease_expires_at LIMIT ? FOR UPDATE SKIP LOCKED) c
                 WHERE m.job_id = c.job_id AND m.id = c.id
                RETURNING m.job_id, m.id, CASE WHEN m.status = 'DEAD_LETTER' THEN 1 ELSE 0 END
                """, (rs, n) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3)},
                maxAttempts, maxAttempts, maxAttempts, ts(now), backoffMax.toMillis(), backoff.toMillis(),
                maxAttempts, ts(now), code, ts(now), ts(now), limit);
        List<LeaseKey> dead = new ArrayList<>();
        List<Long> jobs = new ArrayList<>();
        for (long[] row : rows) {
            if (!jobs.contains(row[0])) {
                jobs.add(row[0]);
            }
            if (row[2] == 1) {
                dead.add(new LeaseKey(row[0], row[1], null));
            }
        }
        return new ReclaimResult(rows.size(), jobs, dead);
    }

    /** 외부 객체 id를 돌려준다(이슈 source_path). */
    public String externalObjectId(long jobId, long itemId) {
        return jdbc.queryForObject("SELECT external_object_id FROM migration_item WHERE job_id = ? AND id = ?",
                String.class, jobId, itemId);
    }

    public record LeaseKey(long jobId, long id, String claimToken) {
    }

    public record ReclaimResult(int reclaimed, List<Long> jobIds, List<LeaseKey> deadLettered) {
    }

    static void requireLedgerTable(String table) {
        if (!table.equals("migration_item") && !table.equals("migration_blob")) {
            throw new IllegalArgumentException("not a ledger table: " + table);
        }
    }

    static Timestamp ts(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static List<ClaimedItem> sortById(List<ClaimedItem> claimed) {
        List<ClaimedItem> sorted = new ArrayList<>(claimed);
        sorted.sort((a, b) -> Long.compare(a.id(), b.id()));
        return sorted;
    }

    private static final RowMapper<ClaimedItem> ROW = (rs, n) -> new ClaimedItem(
            rs.getLong("job_id"), rs.getLong("id"), rs.getString("claim_token"),
            MigrationStage.valueOf(rs.getString("stage")), rs.getString("external_object_id"),
            rs.getString("source_version"), rs.getString("source_checksum"), rs.getString("payload_ref"),
            (Long) rs.getObject("target_page_id", Long.class), (Integer) rs.getObject("sibling_order", Integer.class),
            rs.getInt("retry_count"), instant(rs, "deferred_since"), instant(rs, "lease_expires_at"));
}
