package com.platform.migrationservice.migration.notion.engine;

import com.platform.migrationservice.migration.ImportKeys;
import com.platform.migrationservice.migration.blob.BlobLedger;
import com.platform.migrationservice.migration.blob.BlobTransferPort;
import com.platform.migrationservice.migration.blob.BlobTransferService;
import com.platform.migrationservice.migration.confluence.media.MigrationAttachmentImporter;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.migration.worker.MigrationStageIssue;
import com.platform.migrationservice.migration.worker.MigrationStageWork;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 노션 첨부를 엔진 통합 전송 포트({@link BlobTransferPort})로 옮긴다 — 원본을 여는 일은
 * {@link NotionBlobSourceOpeners}(locator kind {@code NOTION_EXPORT_ENTRY}·{@code NOTION_FILE})가 한다.
 *
 * <p>순서는 DC와 같다: MEDIA_COPY가 {@link #stage}(지문 → IR 재정규화), RESOLVE가 문서를 만든 뒤 {@link #upload}
 * (위키 첨부 확정 → 본문 {@code attachment:} 참조를 위키가 준 주소로). 첨부 하나 실패로 문서를 버리지 않는다 —
 * 그 blob만 데드레터와 경고. 원본·위키에 닿지 못한 것(재시도 가능)은 단계 실패로 올린다(삼키지 않는다).</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class NotionAttachments {

    static final String NOT_COPIED = "NOTION_MEDIA_NOT_COPIED";

    private final BlobTransferPort port;
    private final NotionBlobLedger blobs;
    private final NotionStageSupport support;

    /** MEDIA_COPY — 아직 지문을 모르는 행을 스테이징(1차 패스·스풀)한다. 지문을 아는 행이 하나라도 있으면 resolvable. */
    public StageResult stage(MigrationStageWork work) {
        List<MigrationStageIssue> issues = new ArrayList<>();
        boolean any = false;
        for (BlobLedger.BlobRow row : blobs.forItem(work.jobId(), work.itemId())) {
            if (row.completed() || "DEAD_LETTER".equals(row.status()) || "SKIPPED".equals(row.status())) {
                any |= NotionBlobLedger.resolvable(row);
                continue;
            }
            if (row.staged()) {
                any = true;
                continue;
            }
            try {
                port.stage(work.jobId(), row.id());
                any = true;
            } catch (MigrationStageException exception) {
                if (exception.isRetryable()) {
                    throw exception;
                }
                giveUp(work, row, exception.getCode(), issues);
            }
        }
        return new StageResult(any, issues);
    }

    public record StageResult(boolean resolvable, List<MigrationStageIssue> issues) {
    }

    /**
     * RESOLVE — 문서가 생긴 뒤 지문을 아는 행을 위키 첨부로 확정한다. 끝난 행은 원장의 결과를 그대로 쓴다(재전송 없음).
     * 돌려준 목록으로 {@link MigrationAttachmentImporter#rewrite}가 본문 참조를 바꾼다.
     */
    public MigrationAttachmentImporter.Registered upload(MigrationStageWork work, long pageId) {
        Map<String, MigrationAttachmentImporter.Registered.Entry> byFilename = new LinkedHashMap<>();
        List<MigrationStageIssue> issues = new ArrayList<>();
        for (BlobLedger.BlobRow row : blobs.forItem(work.jobId(), work.itemId())) {
            if (!NotionBlobLedger.resolvable(row)) {
                continue;
            }
            String key = support.readJson(row.locatorJson(), NotionIssues.SNAPSHOT_INVALID).path("key").asText("");
            try {
                BlobTransferService.Uploaded uploaded = port.upload(work.jobId(), row.id(), work.requestedBy(), pageId,
                        importKey(work, key), false);
                byFilename.put(row.filename(), new MigrationAttachmentImporter.Registered.Entry(
                        uploaded.attachmentId(), uploaded.inlineUrl(), uploaded.downloadUrl(), row.mediaType()));
            } catch (MigrationStageException exception) {
                if (exception.isRetryable() && !BlobTransferService.SIZE_MISMATCH.equals(exception.getCode())) {
                    throw exception;
                }
                giveUp(work, row, exception.getCode(), issues);
            }
        }
        return new MigrationAttachmentImporter.Registered(byFilename, issues);
    }

    /**
     * 위키 첨부 멱등 키. {@code X-Import-Key} 헤더로 가므로 출력 가능한 ASCII만 — 내보내기 키에는 한글 경로가 들어
     * 있어 그대로 실으면 HTTP 헤더가 거부된다(실측). 그런 키는 sha256으로 접는다(결정적이라 재시도·재실행이 같은 키다).
     */
    static String importKey(MigrationStageWork work, String blobKey) {
        String safe = blobKey.chars().allMatch(c -> c > 0x20 && c < 0x7f) ? blobKey
                : "h-" + NotionExportDiscoverySource.sha256(blobKey);
        return ImportKeys.attachment(work.provider(), work.sourceInstanceId(), safe);
    }

    /** 원본이 바뀌지 않아 문서를 다시 쓰지 않는 항목·dry-run — 이번 잡에 담긴 그 문서의 blob을 닫는다(잡이 RUNNING에 묶이지 않게). */
    public void skipUnchanged(MigrationStageWork work) {
        blobs.ledger().closeOpenBlobs(work.jobId(), work.itemId(), "SKIPPED", "SOURCE_UNCHANGED", Instant.now());
    }

    private void giveUp(MigrationStageWork work, BlobLedger.BlobRow row, String code,
                        List<MigrationStageIssue> issues) {
        log.warn("노션 첨부를 옮기지 못했다: job={} item={} blob={} code={}", work.jobId(), work.itemId(), row.id(), code);
        blobs.ledger().deadLetter(work.jobId(), row.id(), code, Instant.now());
        issues.add(MigrationStageIssue.warning(NOT_COPIED, "blob:" + row.id()));
    }
}
