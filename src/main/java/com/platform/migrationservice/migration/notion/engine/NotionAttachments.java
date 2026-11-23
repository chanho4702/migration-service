package com.platform.migrationservice.migration.notion.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.platform.migrationservice.migration.ImportKeys;
import com.platform.migrationservice.migration.blob.BlobLedger;
import com.platform.migrationservice.migration.blob.BlobSource;
import com.platform.migrationservice.migration.blob.BlobTransferService;
import com.platform.migrationservice.migration.confluence.media.MigrationAttachmentImporter;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.notion.api.NotionApiException;
import com.platform.migrationservice.migration.notion.api.NotionFileDownloader;
import com.platform.migrationservice.migration.notion.api.NotionFileLocator;
import com.platform.migrationservice.migration.notion.export.NotionArchive;
import com.platform.migrationservice.migration.notion.export.NotionExportException;
import com.platform.migrationservice.migration.notion.export.ZipEntryLocator;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.migration.worker.MigrationStageIssue;
import com.platform.migrationservice.migration.worker.MigrationStageWork;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 노션 첨부 바이트를 엔진 W2 전송 경로({@link BlobTransferService})에 태운다 — 공급자가 할 일은 원본을
 * {@link BlobSource}로 여는 것뿐이다.
 *
 * <ul>
 *   <li><b>내보내기</b> {@code notion-export:p=…}: zip 엔트리. 다시 읽을 수 있어(repeatable) 엔진이 스풀 없이 1차 패스로
 *       해시만 계산하고, 업로드 때 엔트리를 다시 연다(크기·CRC 검증 스트림).</li>
 *   <li><b>API</b> {@code notion-file:…}: 노션 S3 서명 URL은 1시간이면 만료되므로 원장에는 위치만 있다. 열 때마다
 *       블록·속성을 다시 조회해 새 URL을 받는다({@link NotionFileDownloader} — 만료 403이면 한 번 더 조회).
 *       한 번만 받으려고 repeatable=false로 둬서 엔진이 스테이징에 스풀하고 업로드는 스풀에서 보낸다.</li>
 * </ul>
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

    private final BlobTransferService transfer;
    private final NotionBlobLedger blobs;
    private final NotionExportSessions sessions;
    private final NotionApiClients clients;
    private final MigrationJobRepository jobs;
    private final NotionStageSupport support;

    /** MEDIA_COPY — 아직 지문을 모르는 행을 스테이징(1차 패스·스풀)한다. 하나라도 지문을 알게 됐으면 true. */
    public StageResult stage(MigrationStageWork work) {
        List<MigrationStageIssue> issues = new ArrayList<>();
        Sources sources = new Sources(work);
        boolean any = false;
        for (BlobLedger.BlobRow row : blobs.forItem(work.jobId(), work.itemId())) {
            if (row.completed() || "DEAD_LETTER".equals(row.status()) || "SKIPPED".equals(row.status())) {
                any |= row.staged();
                continue;
            }
            if (row.staged()) {
                any = true;
                continue;
            }
            try {
                transfer.stage(work.jobId(), row.id(), sources.open(row), row.declaredSize());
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
     * RESOLVE — 문서가 생긴 뒤 지문을 아는 행을 위키 첨부로 확정한다. 이미 확정된 행은 원장의 결과를 그대로 쓴다(재전송 없음).
     * 돌려준 목록으로 {@link MigrationAttachmentImporter#rewrite}가 본문 참조를 바꾼다.
     */
    public MigrationAttachmentImporter.Registered upload(MigrationStageWork work, long pageId) {
        Map<String, MigrationAttachmentImporter.Registered.Entry> byFilename = new LinkedHashMap<>();
        List<MigrationStageIssue> issues = new ArrayList<>();
        Sources sources = new Sources(work);
        for (BlobLedger.BlobRow row : blobs.forItem(work.jobId(), work.itemId())) {
            if (!NotionBlobLedger.resolvable(row)) {
                continue;
            }
            String key = support.readJson(row.locatorJson(), NotionIssues.SNAPSHOT_INVALID).path("key").asText("");
            try {
                BlobSource source = row.completed() ? null : sources.open(row);
                BlobTransferService.Staged staged = row.completed()
                        ? new BlobTransferService.Staged(row.transferredBytes(), row.actualSha256(), row.mediaType(), null)
                        // 지문은 이미 원장에 있다 — 반복 읽기 원본은 그대로, 스풀 원본은 스풀(없으면 다시 받는다)
                        : transfer.stage(work.jobId(), row.id(), source, row.declaredSize());
                BlobTransferService.Uploaded uploaded = transfer.upload(work.jobId(), row.id(), work.requestedBy(),
                        pageId, importKey(work, key), row.filename(),
                        staged, source, false);
                String type = row.mediaType() != null ? row.mediaType() : staged.contentType();
                byFilename.put(row.filename(), new MigrationAttachmentImporter.Registered.Entry(
                        uploaded.attachmentId(), uploaded.inlineUrl(), uploaded.downloadUrl(), type));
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

    /** 원본이 바뀌지 않아 문서를 다시 쓰지 않는 항목 — 이번 잡에 담긴 그 문서의 blob을 닫는다(잡이 RUNNING에 묶이지 않게). */
    public void skipUnchanged(MigrationStageWork work) {
        blobs.ledger().closeOpenBlobs(work.jobId(), work.itemId(), "SKIPPED", "SOURCE_UNCHANGED", Instant.now());
    }

    private void giveUp(MigrationStageWork work, BlobLedger.BlobRow row, String code,
                        List<MigrationStageIssue> issues) {
        log.warn("노션 첨부를 옮기지 못했다: job={} item={} blob={} code={}", work.jobId(), work.itemId(), row.id(), code);
        blobs.ledger().deadLetter(work.jobId(), row.id(), code, Instant.now());
        issues.add(MigrationStageIssue.warning(NOT_COPIED, "blob:" + row.id()));
    }

    /** 한 항목 처리 동안 원본 열기 도구를 게으르게 준비한다(아카이브 세션·파일 다운로더). */
    private final class Sources {
        private final MigrationStageWork work;
        private NotionArchive archive;
        private NotionFileDownloader downloader;

        private Sources(MigrationStageWork work) {
            this.work = work;
        }

        BlobSource open(BlobLedger.BlobRow row) {
            JsonNode locator = support.readJson(row.locatorJson(), NotionIssues.SNAPSHOT_INVALID);
            String value = locator.path("locator").asText("");
            if (value.startsWith("notion-export:")) {
                return new ExportEntrySource(archive(), ZipEntryLocator.parse(value));
            }
            if (value.startsWith("notion-file:")) {
                return new NotionFileSource(downloader(), NotionFileLocator.parse(value), work);
            }
            throw MigrationStageException.permanent(NotionIssues.SOURCE_INVALID);
        }

        private NotionArchive archive() {
            if (archive == null) {
                archive = sessions.session(work.jobId(), support.source(work)).archive();
            }
            return archive;
        }

        private NotionFileDownloader downloader() {
            if (downloader == null) {
                MigrationSource source = support.source(work);
                double budget = NotionApiClients.budget(jobs.findById(work.jobId())
                        .map(job -> job.getOptionsJson()).orElse(null));
                downloader = clients.fileDownloader(source, work.sourceInstanceId(), budget);
            }
            return downloader;
        }
    }

    /** zip 엔트리 — 다시 읽을 수 있다. offset은 앞을 읽어 건너뛴다(압축 엔트리는 임의 접근이 없다). */
    private record ExportEntrySource(NotionArchive archive, ZipEntryLocator locator) implements BlobSource {
        @Override
        public InputStream open(long offset) throws IOException {
            InputStream input;
            try {
                input = archive.open(locator);
            } catch (NotionExportException exception) {
                throw new MigrationStageException("NOTION_EXPORT_" + exception.code().name(), false, exception);
            }
            long remaining = offset;
            while (remaining > 0) {
                long skipped = input.skip(remaining);
                if (skipped <= 0) {
                    input.close();
                    throw new IOException("entry shorter than offset");
                }
                remaining -= skipped;
            }
            return input;
        }

        @Override
        public boolean repeatable() {
            return true;
        }

        @Override
        public Long size() {
            return locator.size();
        }
    }

    /** 노션 호스팅 파일 — 열 때마다 위치로 새 URL을 받는다. 엔진이 스풀하도록 반복 불가로 둔다. */
    private final class NotionFileSource implements BlobSource {
        private final NotionFileDownloader downloader;
        private final NotionFileLocator locator;
        private final MigrationStageWork work;

        private NotionFileSource(NotionFileDownloader downloader, NotionFileLocator locator, MigrationStageWork work) {
            this.downloader = downloader;
            this.locator = locator;
            this.work = work;
        }

        @Override
        public InputStream open(long offset) {
            try {
                return downloader.open(locator, offset).body();
            } catch (NotionApiException exception) {
                if ("external_file".equals(exception.notionCode())) {
                    throw new MigrationStageException("NOTION_EXTERNAL_FILE", false, exception);
                }
                throw NotionIssues.fromApi(exception, clients.limiter(),
                        NotionApiClients.fileSourceRef(work.sourceInstanceId()), NotionApiClients.FILE_BUDGET);
            }
        }

        @Override
        public boolean repeatable() {
            return false;
        }
    }
}
