package com.platform.migrationservice.migration.notion.engine;

import com.platform.migrationservice.migration.MigrationItemIntake;
import com.platform.migrationservice.migration.discovery.DiscoveredBlob;
import com.platform.migrationservice.migration.normalization.DocumentIrAssetRole;
import com.platform.migrationservice.migration.normalization.ResolvedMigrationAsset;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * 노션 첨부의 blob 원장 창구(X-8). 등록은 {@link MigrationItemIntake#upsertBlobs}(멱등 — 같은 blobKey는 한 행),
 * 조회는 이 항목의 행만 job 파티션 키로 읽는다.
 *
 * <p>바이트 전송(W2 엔진 {@code BlobTransfer})은 이 클래스가 하지 않는다. 전송이 끝난 행
 * ({@code status = COMPLETED}, {@code actual_sha256} 있음)만 정규화의 "해결된 자산"이 된다.</p>
 */
@Component
@RequiredArgsConstructor
public class NotionBlobLedger {

    private final MigrationItemIntake intake;
    private final JdbcTemplate jdbc;

    /** 원장의 첨부 한 행(원본 위치 포함 — API 응답에는 싣지 않는 값이라 이 패키지 밖으로 내보내지 않는다). */
    public record BlobRow(long id, String locatorJson, String filename, String mediaType, Long declaredSize,
                          long transferredBytes, String actualSha256, String status, Long targetAttachmentId) {

        public boolean transferred() {
            return "COMPLETED".equals(status) && actualSha256 != null;
        }
    }

    /** @return 소속 문서 항목이 없어 건너뛴 수 */
    public int register(long jobId, List<DiscoveredBlob> blobs) {
        return blobs.isEmpty() ? 0 : intake.upsertBlobs(jobId, blobs);
    }

    public List<BlobRow> forItem(long jobId, long itemId) {
        return jdbc.query("""
                SELECT id, source_locator, filename, media_type, declared_size, transferred_bytes, actual_sha256,
                       status, target_attachment_id
                  FROM migration_blob
                 WHERE job_id = ? AND item_id = ?
                 ORDER BY id
                """, (rs, n) -> new BlobRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                (Long) rs.getObject(5), rs.getLong(6), rs.getString(7), rs.getString(8), (Long) rs.getObject(9)),
                jobId, itemId);
    }

    /** 전송된 행 → IR 자산. mediaId는 blob 키에서 결정적으로 만든다(재정규화해도 같은 값). */
    public static ResolvedMigrationAsset asset(String blobKey, BlobRow row) {
        String type = row.mediaType() == null || row.mediaType().isBlank()
                ? "application/octet-stream" : row.mediaType();
        return new ResolvedMigrationAsset(mediaId(blobKey), null, row.filename(), type, row.transferredBytes(),
                row.actualSha256().toLowerCase(Locale.ROOT),
                type.startsWith("image/") ? DocumentIrAssetRole.INLINE : DocumentIrAssetRole.ATTACHMENT);
    }

    public static String mediaId(String blobKey) {
        try {
            return "media-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(blobKey.getBytes(StandardCharsets.UTF_8))).substring(0, 24);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /** 파일명 확장자로 짐작한 MIME — 전송 단계가 바이트로 다시 판정한다. */
    public static String guessMediaType(String filename) {
        String lower = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".csv")) return "text/csv";
        return null;
    }
}
