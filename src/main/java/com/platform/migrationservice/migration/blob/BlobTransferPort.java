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
public class BlobTransferPort {

    public static final String UNSUPPORTED = "BLOB_SOURCE_UNSUPPORTED";
    public static final String MISSING = "BLOB_NOT_REGISTERED";

    private final BlobTransferService transfer;
    private final BlobLedger ledger;
    private final MigrationJobRepository jobs;
    private final MigrationSourceRepository sources;
    private final ObjectMapper json;
    private final Map<String, BlobSourceOpener> openers = new HashMap<>();

    public BlobTransferPort(BlobTransferService transfer, BlobLedger ledger, MigrationJobRepository jobs,
                            MigrationSourceRepository sources, ObjectMapper json, List<BlobSourceOpener> openers) {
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
        BlobLedger.BlobRow row = row(jobId, blobId);
        return transfer.stage(jobId, blobId, open(row), row.declaredSize());
    }

    /** 문서에 첨부를 확정한다. 아직 스테이징하지 않았거나 스풀이 사라졌으면 먼저 스테이징한다. */
    public BlobTransferService.Uploaded upload(long jobId, long blobId, long actorId, long pageId, String importKey,
                                               boolean deferIndexing) {
        BlobLedger.BlobRow row = row(jobId, blobId);
        if (row.completed()) {
            return new BlobTransferService.Uploaded(row.targetAttachmentId(), row.inlineUrl(), row.downloadUrl(),
                    row.outcome(), row.transferredBytes(), row.actualSha256());
        }
        BlobSource source = open(row);
        BlobTransferService.Staged staged = transfer.stage(jobId, blobId, source, row.declaredSize());
        return transfer.upload(jobId, blobId, actorId, pageId, importKey, row.filename(), staged, source,
                deferIndexing);
    }

    /** stage + upload 한 번에. */
    public BlobTransferService.Uploaded transfer(long jobId, long blobId, long actorId, long pageId, String importKey,
                                                 boolean deferIndexing) {
        return upload(jobId, blobId, actorId, pageId, importKey, deferIndexing);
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
