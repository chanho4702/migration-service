package com.platform.migrationservice.migration.confluence.archive.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.MigrationItemIntake;
import com.platform.migrationservice.migration.confluence.ConfluenceMediaReference;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchiveAttachmentRef;
import com.platform.migrationservice.migration.discovery.DiscoveredBlob;
import com.platform.migrationservice.migration.normalization.DocumentIrAssetRole;
import com.platform.migrationservice.migration.normalization.ResolvedMigrationAsset;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * 아카이브 첨부의 blob 원장 창구(X-8). EXTRACT가 **위치만** 등록하고, 바이트 전송은 W2 {@code BlobTransfer}가 한다.
 *
 * <p>locator(JSON, 만료 없음):
 * {@code {"kind":"confluence-archive","pageId","attachmentId","originalAttachmentId","version","fileName","fileSize","mediaType","current"}}
 * — {@link #refOf(String)}로 {@link ArchiveAttachmentRef}를 되살려 {@code sessions.reader(job, source).locate(ref)} →
 * {@code openAttachment(...)}로 바이트 스트림을 연다(크기·CRC는 스트림 끝에서 검증된다).</p>
 */
@Component
@RequiredArgsConstructor
public class ConfluenceArchiveBlobLedger {

    public static final String KIND = "confluence-archive";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final MigrationItemIntake intake;
    private final JdbcTemplate jdbc;

    public record BlobRow(long id, String blobKeyHash, String locatorJson, String filename, String mediaType,
                          Long declaredSize, long transferredBytes, String actualSha256, String status) {

        public boolean transferred() {
            return "COMPLETED".equals(status) && actualSha256 != null;
        }
    }

    /** blob 키 — 잡 안에서 첨부 한 버전을 가리킨다(원장 source_key는 이 값의 해시). */
    public static String blobKey(ArchiveAttachmentRef ref) {
        return KIND + ":attachment/" + ref.originalAttachmentId() + "/v" + ref.version();
    }

    public static DiscoveredBlob toBlob(String pageExternalId, ArchiveAttachmentRef ref) {
        ObjectNode locator = JSON.createObjectNode();
        locator.put("kind", KIND);
        locator.put("pageId", ref.pageId());
        locator.put("attachmentId", ref.attachmentId());
        locator.put("originalAttachmentId", ref.originalAttachmentId());
        locator.put("version", ref.version());
        locator.put("fileName", ref.fileName());
        locator.put("fileSize", ref.fileSize());
        locator.put("mediaType", ref.mediaType());
        locator.put("current", ref.current());
        return new DiscoveredBlob(pageExternalId, blobKey(ref), locator.toString(), ref.fileName(),
                ref.mediaType() == null || ref.mediaType().isBlank() ? null : ref.mediaType(),
                ref.fileSize() < 0 ? null : ref.fileSize(), null, String.valueOf(ref.version()));
    }

    /** locator → 첨부 참조(W2 전송기가 바이트를 열 때). */
    public static ArchiveAttachmentRef refOf(String locatorJson) {
        try {
            JsonNode n = JSON.readTree(locatorJson);
            if (!KIND.equals(n.path("kind").asText())) {
                throw new IllegalArgumentException("not a confluence-archive locator");
            }
            return new ArchiveAttachmentRef(n.path("pageId").asText(), n.path("attachmentId").asText(),
                    n.path("originalAttachmentId").asText(), n.path("version").asInt(1), n.path("fileName").asText(),
                    n.path("mediaType").asText(""), n.path("fileSize").asLong(-1), n.path("current").asBoolean(true));
        } catch (IOException e) {
            throw new IllegalArgumentException("invalid confluence-archive locator", e);
        }
    }

    /** @return 소속 문서 항목이 없어 건너뛴 수 */
    public int register(long jobId, List<DiscoveredBlob> blobs) {
        return blobs.isEmpty() ? 0 : intake.upsertBlobs(jobId, blobs);
    }

    public List<BlobRow> forItem(long jobId, long itemId) {
        return jdbc.query("""
                SELECT id, source_key, source_locator, filename, media_type, declared_size, transferred_bytes,
                       actual_sha256, status
                  FROM migration_blob
                 WHERE job_id = ? AND item_id = ?
                 ORDER BY id
                """, (rs, n) -> new BlobRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), (Long) rs.getObject(6), rs.getLong(7), rs.getString(8), rs.getString(9)),
                jobId, itemId);
    }

    /**
     * 전송된 현재본 첨부 → 정규화기의 해결된 자산(참조 키 `attachment:파일명` — DC 경로와 같다).
     * 이전 버전 blob은 본문에서 참조하지 않으므로 자산이 아니다.
     */
    public static ResolvedMigrationAsset asset(BlobRow row) {
        ArchiveAttachmentRef ref = refOf(row.locatorJson());
        String type = row.mediaType() == null || row.mediaType().isBlank()
                ? "application/octet-stream" : row.mediaType();
        String reference = ConfluenceMediaReference.attachment(ref.fileName());
        return new ResolvedMigrationAsset(mediaId(reference), reference, ref.fileName(), type,
                row.transferredBytes(), row.actualSha256().toLowerCase(Locale.ROOT),
                type.startsWith("image/") ? DocumentIrAssetRole.INLINE : DocumentIrAssetRole.ATTACHMENT);
    }

    /** DC MEDIA_COPY와 같은 규칙(파일명에서 결정적) — 같은 문서를 DC 델타가 다시 정규화해도 IR이 흔들리지 않는다. */
    static String mediaId(String reference) {
        String filename = reference.substring("attachment:".length());
        try {
            return "media-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(filename.getBytes(StandardCharsets.UTF_8))).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
