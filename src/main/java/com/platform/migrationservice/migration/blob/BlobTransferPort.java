package com.platform.migrationservice.migration.blob;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 첨부 전송 통합 포트(W2) — 모든 공급자가 이것 하나로 첨부를 옮긴다. 원장에 등록된 blob(locator JSON)을
 * {@link BlobSourceOpener}로 열어 {@link BlobTransferService}의 두 단계(스테이징 → 위키 업로드)를 태운다.
 *
 * <p>공급자 handler가 할 일은 셋뿐이다: ① 발견·MEDIA_COPY에서 {@code MigrationItemIntake.upsertBlobs}로 locator와 함께
 * 등록, ② MEDIA_COPY에서 {@link #stage}(지문·스풀 — 페이지가 아직 없을 때), ③ RESOLVE에서 {@link #upload}.
 * 한 번에 하려면 {@link #transfer}. 셋 다 멱등이다 — 끝난 blob은 원장 결과를 그대로 돌려주고, 지문이 있고 스풀이
 * 남았으면 원본을 다시 읽지 않는다. 스풀이 사라졌으면 locator로 원본을 다시 연다.
 */
@Component
@lombok.extern.slf4j.Slf4j
public class BlobTransferPort {

    public static final String UNSUPPORTED = "BLOB_SOURCE_UNSUPPORTED";
    public static final String MISSING = "BLOB_NOT_REGISTERED";
    /** 예상 밖 예외 — 상한 전에는 이 코드로 대기 재시도(문서 시도 수 미소모). */
    public static final String UNEXPECTED_RETRY = "ATTACHMENT_UNEXPECTED_RETRY";
    /** 예상 밖 예외가 상한까지 반복됐다 — 그 첨부만 데드레터. */
    public static final String UNEXPECTED_FAILURE = "ATTACHMENT_UNEXPECTED_FAILURE";

    private final BlobTransferService transfer;
    private final BlobLedger ledger;
    private final MigrationJobRepository jobs;
    private final MigrationSourceRepository sources;
    private final ObjectMapper json;
    private final com.platform.migrationservice.migration.worker.MigrationWorkerProperties worker;
    private final Map<String, BlobSourceOpener> openers = new HashMap<>();

    public BlobTransferPort(BlobTransferService transfer, BlobLedger ledger, MigrationJobRepository jobs,
                            MigrationSourceRepository sources, ObjectMapper json,
                            com.platform.migrationservice.migration.worker.MigrationWorkerProperties worker,
                            List<BlobSourceOpener> openers) {
        this.worker = worker;
        this.transfer = transfer;
        this.ledger = ledger;
        this.jobs = jobs;
        this.sources = sources;
        this.json = json;
        for (BlobSourceOpener opener : openers) {
            String kind = opener.kind().toUpperCase(Locale.ROOT);
            BlobSourceOpener previous = this.openers.putIfAbsent(kind, opener);
            if (previous != null) {
                throw new IllegalStateException("같은 locator 종류를 여는 전략이 둘입니다: " + kind + " — "
                        + previous.getClass().getName() + ", " + opener.getClass().getName());
            }
        }
    }

    /** 원본을 읽어 지문(·스풀)을 남긴다. */
    public BlobTransferService.Staged stage(long jobId, long blobId) {
        return stage(row(jobId, blobId));
    }

    /** 호출자가 이미 읽은 행으로 — 원장을 다시 찾지 않는다(Codex 64 #14). 예상 밖 예외는 이 첨부 단위로 가둔다. */
    public BlobTransferService.Staged stage(BlobLedger.BlobRow row) {
        return isolated(row.jobId(), row.id(), () -> transfer.stage(row, open(row), row.declaredSize()));
    }

    /** 문서에 첨부를 확정한다. 아직 스테이징하지 않았거나 스풀이 사라졌으면 먼저 스테이징한다. */
    public BlobTransferService.Uploaded upload(long jobId, long blobId, long actorId, long pageId, String importKey,
                                               boolean deferIndexing) {
        return upload(row(jobId, blobId), actorId, pageId, importKey, deferIndexing);
    }

    /** 호출자가 이미 읽은 행으로. 스테이징 뒤 확정까지 같은 행을 넘긴다(행 조회 1회). */
    public BlobTransferService.Uploaded upload(BlobLedger.BlobRow row, long actorId, long pageId, String importKey,
                                               boolean deferIndexing) {
        return isolated(row.jobId(), row.id(), () -> doUpload(row, actorId, pageId, importKey, deferIndexing));
    }

    private BlobTransferService.Uploaded doUpload(BlobLedger.BlobRow row, long actorId, long pageId, String importKey,
                                                  boolean deferIndexing) {
        if (row.completed()) {
            return new BlobTransferService.Uploaded(row.targetAttachmentId(), row.inlineUrl(), row.downloadUrl(),
                    row.outcome(), row.transferredBytes(), row.actualSha256());
        }
        BlobSource source = open(row);
        BlobTransferService.Staged staged = transfer.stage(row, source, row.declaredSize());
        return transfer.upload(row, actorId, pageId, importKey, row.filename(), staged, source, deferIndexing);
    }

    /** stage + upload 한 번에. */
    public BlobTransferService.Uploaded transfer(long jobId, long blobId, long actorId, long pageId, String importKey,
                                                 boolean deferIndexing) {
        return upload(jobId, blobId, actorId, pageId, importKey, deferIndexing);
    }

    /**
     * 첨부 경로의 예상 밖 예외(NPE·파서·SDK·헤더 값 오류 …)를 그 첨부 단위로 가둔다. MigrationStageException은 그대로
     * 올린다(호출부가 분류대로 처리). 그 밖의 RuntimeException은 blob {@code retry_count}로 따로 센다 —
     * 상한(max-attempts) 전이면 DEFERRED(문서 항목의 시도 수를 쓰지 않는 대기, 지수 백오프)로 올려 문서째 나중에
     * 다시 돌고(끝난 첨부는 원장·스풀로 건너뛴다), 상한이면 그 첨부만 DEAD_LETTER로 닫고 PERMANENT를 던진다 —
     * 호출부는 PERMANENT를 받으면 그 첨부를 경고로 남기고 문서를 계속 진행한다.
     */
    private <T> T isolated(long jobId, long blobId, java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (MigrationStageException e) {
            throw e;
        } catch (RuntimeException e) {
            int attempts = ledger.countUnexpected(jobId, blobId, UNEXPECTED_RETRY);
            log.error("첨부 전송 중 예상 밖 예외: job={} blob={} attempt={}", jobId, blobId, attempts, e);
            if (attempts == 0 || attempts >= worker.maxAttempts()) {
                ledger.deadLetter(jobId, blobId, UNEXPECTED_FAILURE, java.time.Instant.now());
                throw MigrationStageException.permanent(UNEXPECTED_FAILURE);
            }
            throw MigrationStageException.deferred(UNEXPECTED_RETRY, backoff(attempts));
        }
    }

    private java.time.Duration backoff(int attempts) {
        java.time.Duration base = worker.retryBackoff();
        java.time.Duration max = worker.retryBackoffMax();
        java.time.Duration delay = base.multipliedBy(1L << Math.min(attempts - 1, 20));
        return delay.compareTo(max) > 0 ? max : delay;
    }


    /** 이 원장 행의 locator를 열 전략이 있는가(아카이브처럼 스풀 없이 지문만 남는 원본을 RESOLVE가 다시 열 때). */
    public boolean supportsRow(BlobLedger.BlobRow row) {
        try {
            JsonNode locator = json.readTree(row.locatorJson());
            String kind = locator.path("kind").asText(locator.path("provider").asText(""));
            return supports(kind);
        } catch (Exception e) {
            return false;
        }
    }

    /** 이 locator를 열 전략이 있는가(발견기가 등록 전에 물어볼 수 있다). */
    public boolean supports(String kind) {
        return kind != null && openers.containsKey(kind.toUpperCase(Locale.ROOT));
    }

    private BlobLedger.BlobRow row(long jobId, long blobId) {
        return ledger.find(jobId, blobId).orElseThrow(() -> MigrationStageException.permanent(MISSING));
    }

    /**
     * 원본은 지연 연다 — 스테이징이 끝나 스풀로 충분하면 BlobTransferService가 open()을 부르지 않으므로
     * 노션 URL 재발급·DC 요청 같은 원본 호출이 생기지 않는다.
     */
    private BlobSource open(BlobLedger.BlobRow row) {
        MigrationJob job = jobs.findById(row.jobId()).orElseThrow(() -> MigrationStageException.permanent(MISSING));
        JsonNode locator;
        try {
            locator = json.readTree(row.locatorJson());
        } catch (Exception e) {
            throw MigrationStageException.permanent(UNSUPPORTED);
        }
        String kind = locator.path("kind").asText(locator.path("provider").asText(job.getProvider().name()));
        BlobSourceOpener opener = openers.get(kind.toUpperCase(Locale.ROOT));
        if (opener == null) {
            throw MigrationStageException.permanent(UNSUPPORTED);
        }
        MigrationSource source = sources.findById(row.jobId()).orElse(null);
        BlobSourceOpener.Context context = new BlobSourceOpener.Context(row.jobId(), job.getProvider(), row, locator,
                source);
        return new LazyBlobSource(opener, context, row.declaredSize());
    }

    private static final class LazyBlobSource implements BlobSource {
        private final BlobSourceOpener opener;
        private final BlobSourceOpener.Context context;
        private final Long declaredSize;
        private BlobSource delegate;

        LazyBlobSource(BlobSourceOpener opener, BlobSourceOpener.Context context, Long declaredSize) {
            this.opener = opener;
            this.context = context;
            this.declaredSize = declaredSize;
        }

        private BlobSource delegate() {
            if (delegate == null) {
                delegate = opener.open(context);
            }
            return delegate;
        }

        @Override
        public java.io.InputStream open(long offset) throws java.io.IOException {
            return delegate().open(offset);
        }

        @Override
        public boolean repeatable() {
            return delegate().repeatable();
        }

        @Override
        public Long size() {
            Long size = delegate == null ? null : delegate.size();
            return size != null ? size : declaredSize;
        }
    }
}
