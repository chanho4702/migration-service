package com.platform.migrationservice.migration.notion.engine;

import com.platform.migrationservice.migration.MigrationItemIntake;
import com.platform.migrationservice.migration.blob.BlobLedger;
import com.platform.migrationservice.migration.discovery.DiscoveredBlob;
import com.platform.migrationservice.migration.normalization.DocumentIrAssetRole;
import com.platform.migrationservice.migration.normalization.ResolvedMigrationAsset;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * 노션 첨부의 blob 원장 창구(X-8) — 엔진 W2 {@link BlobLedger} 위의 얇은 층. 등록은
 * {@link MigrationItemIntake#upsertBlobs}(멱등 — 같은 blobKey는 한 행), 조회·상태는 {@link BlobLedger}.
 *
 * <p>정규화의 "해결된 자산"은 <b>지문을 아는 행</b>({@link BlobLedger.BlobRow#staged()} — MEDIA_COPY가 1차 패스·스풀로
 * sha256을 계산했다)이다. 위키 업로드는 문서가 생긴 뒤 RESOLVE가 한다(DC와 같은 순서).</p>
 */
@Component
@RequiredArgsConstructor
public class NotionBlobLedger {

    private final MigrationItemIntake intake;
    private final BlobLedger ledger;

    /** @return 소속 문서 항목이 없어 건너뛴 수 */
    public int register(long jobId, List<DiscoveredBlob> blobs) {
        return blobs.isEmpty() ? 0 : intake.upsertBlobs(jobId, blobs);
    }

    public List<BlobLedger.BlobRow> forItem(long jobId, long itemId) {
        return ledger.forItem(jobId, itemId);
    }

    public BlobLedger ledger() {
        return ledger;
    }

    /** IR 자산으로 쓸 수 있는 행 — 지문을 알고, 포기(데드레터·건너뜀)하지 않았다. */
    public static boolean resolvable(BlobLedger.BlobRow row) {
        return row.staged() && !"DEAD_LETTER".equals(row.status()) && !"SKIPPED".equals(row.status());
    }

    /** 지문을 아는 행 → IR 자산. mediaId는 blob 키에서 결정적으로 만든다(재정규화해도 같은 값). */
    public static ResolvedMigrationAsset asset(String blobKey, BlobLedger.BlobRow row) {
        String type = row.mediaType() == null || row.mediaType().isBlank()
                ? "application/octet-stream" : row.mediaType();
        long size = row.declaredSize() != null ? row.declaredSize() : row.transferredBytes();
        return new ResolvedMigrationAsset(mediaId(blobKey), null, row.filename(), type, size,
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

    /**
     * 한 문서 안에서 첨부 파일명을 유일하게 만든다. 본문 참조(`attachment:파일명`)와 업로드 결과 대조가 파일명
     * 기준이라, 같은 이름이 둘이면 뒤 파일이 앞 파일 자리를 덮고 두 참조가 한 첨부로 간다(Codex 65). 겹치면
     * 확장자 앞에 안정적인 구분자(블록 id·경로 해시 앞부분)를 붙인다 — 재실행해도 같은 이름이다.
     */
    public static String uniqueName(java.util.Set<String> used, String name, String discriminator) {
        String candidate = name;
        if (!used.add(candidate.toLowerCase(Locale.ROOT))) {
            int dot = name.lastIndexOf('.');
            String stem = dot > 0 ? name.substring(0, dot) : name;
            String extension = dot > 0 ? name.substring(dot) : "";
            candidate = stem + "-" + discriminator + extension;
            int counter = 2;
            while (!used.add(candidate.toLowerCase(Locale.ROOT))) {
                candidate = stem + "-" + discriminator + "-" + counter++ + extension;
            }
        }
        return candidate;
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
