package com.platform.migrationservice.migration.notion.engine;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 아카이브 색인 빌드 상태({@code migration_archive_index}) — "첫 노드 한 곳만 만든다"의 정본.
 *
 * <p>잡 행을 잠그지 않고(원장 규칙) 색인 상태 행을 {@code FOR UPDATE}로 잡아 판정한다.
 * <ul>
 *   <li>READY + 지문 같음 → 그대로 쓴다(재시작·다른 노드).</li>
 *   <li>BUILDING + lease 유효 + 다른 노드 → BUSY(호출자는 THROTTLED로 잠깐 물러난다).</li>
 *   <li>그 밖(없음·FAILED·lease 만료·지문 바뀜·내가 소유) → 내가 BUILD. {@code build_count}를 올리고, 반쯤 넣다 죽은
 *       엔트리는 지운다.</li>
 * </ul>
 * 빌드 중 lease는 배치마다 {@link #renew}로 연장한다 — 소유를 잃은 노드(lease 만료 뒤 다른 노드가 가져감)는 연장이
 * 0행이 되어 즉시 멈춘다(펜싱). 마감({@link #finish})도 소유 조건 UPDATE다.</p>
 */
@Component
@RequiredArgsConstructor
public class ArchiveIndexStore {

    private final JdbcTemplate jdbc;
    private final PlatformTransactionManager transactionManager;

    public enum Claim { READY, BUILD, BUSY, FAILED }

    /** 색인 상태 한 행. */
    public record IndexState(String state, String fingerprint, String owner, Instant leaseExpiresAt, int buildCount,
                             long entries, long pages, long assets, String summaryJson, String errorCode) {
    }

    public record ClaimResult(Claim claim, IndexState state) {
    }

    public ClaimResult claim(long jobId, String format, String fingerprint, String owner, Duration lease,
                             Instant now) {
        ClaimResult result = new TransactionTemplate(transactionManager).execute(status -> {
            jdbc.update("""
                    INSERT INTO migration_archive_index (job_id, format, fingerprint, state, updated_at)
                    VALUES (?, ?, ?, 'FAILED', now())
                    ON CONFLICT (job_id) DO NOTHING
                    """, jobId, format, fingerprint);
            IndexState current = lockedState(jobId);
            boolean sameSource = fingerprint.equals(current.fingerprint());
            if ("READY".equals(current.state()) && sameSource) {
                return new ClaimResult(Claim.READY, current);
            }
            boolean leased = current.leaseExpiresAt() != null && current.leaseExpiresAt().isAfter(now);
            if ("BUILDING".equals(current.state()) && leased && !owner.equals(current.owner())) {
                return new ClaimResult(Claim.BUSY, current);
            }
            // 같은 원본이 아카이브 자체 문제로 거부됐다면 다시 훑어도 같다 — 다시 만들지 않고 그 사유를 돌려준다
            if ("FAILED".equals(current.state()) && sameSource && current.buildCount() > 0
                    && isArchiveRejection(current.errorCode())) {
                return new ClaimResult(Claim.FAILED, current);
            }
            jdbc.update("""
                    UPDATE migration_archive_index
                       SET format = ?, fingerprint = ?, state = 'BUILDING', owner = ?, lease_expires_at = ?,
                           build_count = build_count + 1, entries = 0, pages = 0, assets = 0, declared_bytes = 0,
                           summary_json = NULL, error_code = NULL, started_at = ?, finished_at = NULL,
                           updated_at = now()
                     WHERE job_id = ?
                    """, format, fingerprint, owner, Timestamp.from(now.plus(lease)), Timestamp.from(now), jobId);
            return new ClaimResult(Claim.BUILD, lockedState(jobId));
        });
        if (result != null && result.claim() == Claim.BUILD) {
            // 이전 시도(죽은 노드·바뀐 원본)가 남긴 엔트리 — 소유를 잡은 뒤 지운다. 파티션 키가 WHERE에 있다.
            jdbc.update("DELETE FROM migration_archive_entry WHERE job_id = ?", jobId);
        }
        return result;
    }

    /** lease 연장. 소유를 잃었으면 false. */
    public boolean renew(long jobId, String owner, Duration lease) {
        return jdbc.update("""
                UPDATE migration_archive_index SET lease_expires_at = ?, updated_at = now()
                 WHERE job_id = ? AND owner = ? AND state = 'BUILDING'
                """, Timestamp.from(Instant.now().plus(lease)), jobId, owner) == 1;
    }

    public boolean finish(long jobId, String owner, long entries, long pages, long assets, long declaredBytes,
                          String summaryJson) {
        return jdbc.update("""
                UPDATE migration_archive_index
                   SET state = 'READY', owner = NULL, lease_expires_at = NULL, entries = ?, pages = ?, assets = ?,
                       declared_bytes = ?, summary_json = ?, finished_at = now(), updated_at = now()
                 WHERE job_id = ? AND owner = ? AND state = 'BUILDING'
                """, entries, pages, assets, declaredBytes, summaryJson, jobId, owner) == 1;
    }

    public void fail(long jobId, String owner, String errorCode) {
        jdbc.update("""
                UPDATE migration_archive_index
                   SET state = 'FAILED', owner = NULL, lease_expires_at = NULL, error_code = ?, finished_at = now(),
                       updated_at = now()
                 WHERE job_id = ? AND owner = ? AND state = 'BUILDING'
                """, errorCode, jobId, owner);
    }

    public Optional<IndexState> read(long jobId) {
        List<IndexState> rows = jdbc.query(SELECT, (rs, n) -> state(rs), jobId);
        return rows.stream().findFirst();
    }

    private IndexState lockedState(long jobId) {
        return jdbc.queryForObject(SELECT + " FOR UPDATE", (rs, n) -> state(rs), jobId);
    }

    private static final String SELECT = """
            SELECT state, fingerprint, owner, lease_expires_at, build_count, entries, pages, assets, summary_json,
                   error_code
              FROM migration_archive_index WHERE job_id = ?""";

    private static IndexState state(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp lease = rs.getTimestamp("lease_expires_at");
        return new IndexState(rs.getString("state"), rs.getString("fingerprint"), rs.getString("owner"),
                lease == null ? null : lease.toInstant(), rs.getInt("build_count"), rs.getLong("entries"),
                rs.getLong("pages"), rs.getLong("assets"), rs.getString("summary_json"), rs.getString("error_code"));
    }

    /** 아카이브 자체가 거부된 사유(포맷·폭탄·경로·손상) — IO·lease 상실처럼 다시 하면 될 수 있는 것은 아니다. */
    static boolean isArchiveRejection(String code) {
        if (code == null || !code.startsWith("NOTION_EXPORT_")) {
            return false;
        }
        try {
            com.platform.migrationservice.migration.notion.export.NotionExportErrorCode.valueOf(
                    code.substring("NOTION_EXPORT_".length()));
            return true;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    /** 관측·테스트용 — 잡 색인 엔트리 수(파티션 키 조건). */
    public long countEntries(long jobId) {
        Long count = jdbc.queryForObject("SELECT count(*) FROM migration_archive_entry WHERE job_id = ?", Long.class,
                jobId);
        return count == null ? 0 : count;
    }
}
