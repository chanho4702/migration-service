package com.platform.migrationservice.migration.blob;

import com.platform.migrationservice.migration.model.MigrationItem;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 첨부 원장(`migration_blob`·`migration_blob_part`) 읽기·쓰기(W2). 모든 SQL에 job_id를 넣는다(파티션).
 *
 * <p>blob 행은 소속 문서 항목이 RESOLVE에서 처리한다(문서 lease 아래). 전송이 끝난 행은 COMPLETED/DONE이고
 * 위키 첨부 id·주소를 들고 있어 재시도·재이관이 다시 보내지 않는다. 파트 원장은 세션 재개의 엔진 쪽 기록이다
 * (정본은 위키의 receivedParts — 엔진은 그 목록을 믿고 이 원장은 complete 본문·관측용이다).
 */
@Component
@RequiredArgsConstructor
public class BlobLedger {

    private final JdbcTemplate jdbc;

    public record BlobRow(long jobId, long id, long itemId, String sourceKey, String locatorJson, String filename,
                          String mediaType, Long declaredSize, String declaredSha256, long transferredBytes,
                          String actualSha256, String uploadSessionId, Long targetAttachmentId, String status,
                          String inlineUrl, String downloadUrl, String outcome, int sessionAttempts,
                          Long stagedSize) {

        public boolean completed() {
            return "COMPLETED".equals(status) && targetAttachmentId != null;
        }

        public boolean staged() {
            return actualSha256 != null;
        }
    }

    public record PartRow(int partNumber, long offset, long length, String etag, String sha256, boolean uploaded) {
    }

    private static final String COLUMNS = """
            job_id, id, item_id, source_key, source_locator, filename, media_type, declared_size, declared_sha256,
            transferred_bytes, actual_sha256, upload_session_id, target_attachment_id, status, target_inline_url,
            target_download_url, target_outcome, session_attempts, staged_size
            """;

    private static final RowMapper<BlobRow> ROW = (rs, n) -> new BlobRow(rs.getLong("job_id"), rs.getLong("id"),
            rs.getLong("item_id"), rs.getString("source_key"), rs.getString("source_locator"), rs.getString("filename"),
            rs.getString("media_type"), rs.getObject("declared_size", Long.class), rs.getString("declared_sha256"),
            rs.getLong("transferred_bytes"), rs.getString("actual_sha256"), rs.getString("upload_session_id"),
            rs.getObject("target_attachment_id", Long.class), rs.getString("status"), rs.getString("target_inline_url"),
            rs.getString("target_download_url"), rs.getString("target_outcome"), rs.getInt("session_attempts"),
            rs.getObject("staged_size", Long.class));

    public Optional<BlobRow> find(long jobId, long blobId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM migration_blob WHERE job_id = ? AND id = ?", ROW, jobId, blobId)
                .stream().findFirst();
    }

    /** blobKey(DiscoveredBlob과 같은 값)로 찾는다. */
    public Optional<BlobRow> findByKey(long jobId, String blobKey) {
        return jdbc.query("SELECT " + COLUMNS + " FROM migration_blob WHERE job_id = ? AND source_key = ?", ROW, jobId,
                MigrationItem.sourceKeyFor(blobKey)).stream().findFirst();
    }

    public List<BlobRow> forItem(long jobId, long itemId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM migration_blob WHERE job_id = ? AND item_id = ? ORDER BY id",
                ROW, jobId, itemId);
    }

    /**
     * 이 문서에 아직 끝나지 않은 첨부가 있는가 — 첨부 재시도(blobs/retry)가 되돌린 행. 원본이 그대로라 문서를 다시
     * 쓰지 않는 경로에서도 이 첨부들은 옮겨야 한다(문서 갱신·새 리비전 없이 첨부와 본문 참조만).
     */
    public boolean hasOpen(long jobId, long itemId) {
        Boolean open = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM migration_blob WHERE job_id = ? AND item_id = ?
                                  AND status IN ('PENDING', 'RETRY_WAIT', 'DEFERRED', 'RUNNING'))
                """, Boolean.class, jobId, itemId);
        return Boolean.TRUE.equals(open);
    }

    /** 부모 항목이 이 토큰으로 아직 RUNNING인가 — blob 변경 문장에 붙인다({@link BlobFence}). */
    private static final String FENCE = """
             AND EXISTS (SELECT 1 FROM migration_item i WHERE i.job_id = migration_blob.job_id
                            AND i.id = migration_blob.item_id AND i.status = 'RUNNING' AND i.claim_token = ?)""";

    /** 펜싱된 갱신. 0건이면 점유를 잃었는지 따로 보고, 잃었으면 멈춘다(그 밖의 조건으로 0건이면 그대로 0). */
    private int fencedUpdate(String sql, Object... args) {
        BlobFence.Context fence = BlobFence.current();
        if (fence == null) {
            return jdbc.update(sql, args);
        }
        int n = jdbc.update(sql.stripTrailing() + " " + FENCE, append(args, fence.claimToken()));
        if (n == 0) {
            requireFence();
        }
        return n;
    }

    /** 펜싱 문맥이 있으면 부모 항목 점유를 확인한다(INSERT·DELETE처럼 문장에 붙이기 어려운 쓰기 전에). */
    void requireFence() {
        BlobFence.Context fence = BlobFence.current();
        if (fence == null) {
            return;
        }
        Boolean held = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM migration_item WHERE job_id = ? AND id = ? AND status = 'RUNNING'
                                  AND claim_token = ?)
                """, Boolean.class, fence.jobId(), fence.itemId(), fence.claimToken());
        if (!Boolean.TRUE.equals(held)) {
            throw com.platform.migrationservice.migration.worker.MigrationStageException.retryable(BlobFence.LOST);
        }
    }

    private static Object[] append(Object[] args, Object extra) {
        Object[] out = java.util.Arrays.copyOf(args, args.length + 1);
        out[args.length] = extra;
        return out;
    }

    /** 스풀·1차 패스로 원본 바이트의 지문을 알았다. */
    public void markStaged(long jobId, long blobId, long size, String sha256, String mediaType) {
        fencedUpdate("""
                UPDATE migration_blob SET actual_sha256 = ?, staged_size = ?, declared_size = COALESCE(declared_size, ?),
                       media_type = COALESCE(?, media_type), updated_at = now(), lock_version = lock_version + 1
                 WHERE job_id = ? AND id = ?
                """, sha256, size, size, mediaType, jobId, blobId);
    }

    /** 새 업로드 세션 — 이전 세션의 파트 기록은 버린다. */
    public void bindSession(long jobId, long blobId, String uploadId, boolean fresh) {
        requireFence();
        if (fresh) {
            jdbc.update("DELETE FROM migration_blob_part WHERE job_id = ? AND blob_id = ?", jobId, blobId);
        }
        fencedUpdate("""
                UPDATE migration_blob SET upload_session_id = ?, session_attempts = session_attempts + ?,
                       updated_at = now(), lock_version = lock_version + 1
                 WHERE job_id = ? AND id = ?
                """, uploadId, fresh ? 1 : 0, jobId, blobId);
    }

    public void recordPart(long jobId, long blobId, int partNumber, long offset, long length, String etag,
                           String sha256, long transferredBytes) {
        requireFence();
        jdbc.update("""
                INSERT INTO migration_blob_part (job_id, blob_id, part_number, byte_offset, byte_length, etag, sha256,
                                                 status, uploaded_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UPLOADED', now())
                ON CONFLICT (job_id, blob_id, part_number) DO UPDATE
                   SET byte_offset = EXCLUDED.byte_offset, byte_length = EXCLUDED.byte_length, etag = EXCLUDED.etag,
                       sha256 = EXCLUDED.sha256, status = 'UPLOADED', uploaded_at = now()
                """, jobId, blobId, partNumber, offset, length, etag, sha256);
        fencedUpdate("UPDATE migration_blob SET transferred_bytes = GREATEST(transferred_bytes, ?), updated_at = now() "
                + "WHERE job_id = ? AND id = ?", transferredBytes, jobId, blobId);
    }

    public List<PartRow> parts(long jobId, long blobId) {
        return jdbc.query("""
                SELECT part_number, byte_offset, byte_length, etag, sha256, status FROM migration_blob_part
                 WHERE job_id = ? AND blob_id = ? ORDER BY part_number
                """, (rs, n) -> new PartRow(rs.getInt(1), rs.getLong(2), rs.getLong(3), rs.getString(4),
                rs.getString(5), "UPLOADED".equals(rs.getString(6))), jobId, blobId);
    }

    /** 위키가 확정했다. */
    public void complete(long jobId, long blobId, long attachmentId, String inlineUrl, String downloadUrl,
                         String outcome, long size, String sha256, Instant now) {
        fencedUpdate("""
                UPDATE migration_blob SET stage = 'DONE', status = 'COMPLETED', target_attachment_id = ?,
                       target_inline_url = ?, target_download_url = ?, target_outcome = ?, transferred_bytes = ?,
                       actual_sha256 = COALESCE(?, actual_sha256), last_error_code = NULL, ready_at = 'epoch',
                       claimed_by = NULL, claim_token = NULL, lease_expires_at = NULL, updated_at = ?,
                       lock_version = lock_version + 1
                 WHERE job_id = ? AND id = ?
                """, attachmentId, inlineUrl, downloadUrl, outcome, size, sha256, Timestamp.from(now), jobId, blobId);
    }

    /** 이 첨부는 옮기지 못한다(상한 초과·원본 없음·재전송 상한) — 문서는 계속 간다. */
    public void deadLetter(long jobId, long blobId, String code, Instant now) {
        fencedUpdate("""
                UPDATE migration_blob SET status = 'DEAD_LETTER', last_error_code = ?, dead_lettered_at = ?,
                       claimed_by = NULL, claim_token = NULL, lease_expires_at = NULL, updated_at = now(),
                       lock_version = lock_version + 1
                 WHERE job_id = ? AND id = ? AND status <> 'COMPLETED'
                """, code, Timestamp.from(now), jobId, blobId);
    }

    /**
     * 첨부 단위의 예상 밖 실패를 센다(blob {@code retry_count}). 문서 항목의 시도 수와 따로 센다 — 첨부 하나 때문에
     * 문서가 데드레터로 가지 않게.
     *
     * @return 늘어난 뒤의 횟수(행이 없거나 이미 끝났으면 0)
     */
    public int countUnexpected(long jobId, long blobId, String code) {
        requireFence();
        java.util.List<Integer> rows = jdbc.queryForList("""
                UPDATE migration_blob SET retry_count = retry_count + 1, last_error_code = ?, updated_at = now(),
                       lock_version = lock_version + 1
                 WHERE job_id = ? AND id = ? AND status NOT IN ('COMPLETED', 'DEAD_LETTER', 'SKIPPED')
                RETURNING retry_count
                """, Integer.class, code, jobId, blobId);
        return rows.isEmpty() ? 0 : rows.get(0);
    }

    public void noteError(long jobId, long blobId, String code) {
        fencedUpdate("UPDATE migration_blob SET last_error_code = ?, updated_at = now() WHERE job_id = ? AND id = ?",
                code, jobId, blobId);
    }

    /**
     * 문서 항목이 끝났거나 데드레터가 됐다 — 아직 끝나지 않은 그 문서의 blob을 닫는다. 그대로 두면 잡이 영원히
     * RUNNING으로 남는다(blob은 집계상 활성).
     */
    public int closeOpenBlobs(long jobId, long itemId, String status, String reason, Instant now) {
        if ("SKIPPED".equals(status)) {
            return jdbc.update("""
                    UPDATE migration_blob SET status = 'SKIPPED', skip_reason = ?, claimed_by = NULL, claim_token = NULL,
                           lease_expires_at = NULL, updated_at = now(), lock_version = lock_version + 1
                     WHERE job_id = ? AND item_id = ? AND status IN ('PENDING', 'RETRY_WAIT', 'DEFERRED', 'RUNNING')
                    """, reason, jobId, itemId);
        }
        return jdbc.update("""
                UPDATE migration_blob SET status = 'DEAD_LETTER', last_error_code = ?, dead_lettered_at = ?,
                       claimed_by = NULL, claim_token = NULL, lease_expires_at = NULL, updated_at = now(),
                       lock_version = lock_version + 1
                 WHERE job_id = ? AND item_id = ? AND status IN ('PENDING', 'RETRY_WAIT', 'DEFERRED', 'RUNNING')
                """, reason, Timestamp.from(now), jobId, itemId);
    }
}
