package com.platform.migrationservice.migration.blob;

import com.platform.migrationservice.migration.confluence.media.MigrationMediaTypes;
import com.platform.migrationservice.migration.staging.StagingVolume;
import com.platform.migrationservice.migration.worker.MigrationMetrics;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.wiki.WikiImportCodes;
import com.platform.migrationservice.wiki.WikiUploadClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 첨부 바이트 경로(W2, 10_planner_spec §C-1 · 30_backend_contract E-2.12).
 *
 * <p>두 단계다.
 * <ol>
 *   <li>{@link #stage} — 원본을 읽어 크기·sha256·형식을 안다. 반복 읽기 가능한 원본(파일·zip 엔트리)은 1차 패스로
 *       해시만 계산하고 바이트는 두지 않는다. 반복 불가 원본(REST 다운로드·만료 URL)은 스테이징
 *       {@code blobs/{job}/{blobId}.bin}에 스풀한다. 상한({@code MIGRATION_MAX_ATTACHMENT_BYTES})을 넘으면
 *       {@link #TOO_LARGE}.</li>
 *   <li>{@link #upload} — 문서가 생긴 뒤. {@code rawMaxBytes} 이하는 raw 한 요청, 넘으면 업로드 세션. 세션은
 *       위키가 준 불투명 파트 대상(proxy 상대경로 / presigned 절대 URL)으로 파트를 순서대로 보낸다.
 *       재시작하면 같은 {@code X-Import-Key}로 begin해 위키의 receivedParts 밖의 파트만 보낸다(재개).</li>
 * </ol>
 * 오류: 409 + 세션 FAILED/UPLOAD_GONE → 같은 키로 새 세션·처음부터, 422(전송 손상) → 그 파트 한 번 재전송,
 * complete 422·FAILED → 새 세션(최대 {@code session-attempts}회, 넘으면 {@link #UPLOAD_FAILED} 비재시도),
 * 429 → THROTTLED(위 계층이 미룬다), presigned 연결 실패 → 그 파트만 proxy로 강등.
 * 힙은 파트 버퍼 없이 스트림만 쓴다(파트 sha256은 원본을 한 번 더 읽어 계산).
 */
@Service
@Slf4j
public class BlobTransferService {

    public static final String TOO_LARGE = "ATTACHMENT_TOO_LARGE";
    public static final String SIZE_MISMATCH = "ATTACHMENT_SIZE_MISMATCH";
    public static final String UPLOAD_FAILED = "WIKI_UPLOAD_FAILED";
    public static final String SOURCE_GONE = "ATTACHMENT_SPOOL_MISSING";

    private static final int BUFFER = 64 * 1024;

    private final WikiUploadClient wiki;
    private final BlobLedger ledger;
    private final StagingVolume staging;
    private final MigrationMetrics metrics;
    private final long maxAttachmentBytes;
    private final int maxSessionAttempts;
    private final Duration verifyPoll;
    private final Duration verifyTimeout;
    private final Map<String, long[]> presignReach = new ConcurrentHashMap<>();

    public BlobTransferService(WikiUploadClient wiki, BlobLedger ledger, StagingVolume staging, MigrationMetrics metrics,
                               @Value("${platform.migration.max-attachment-bytes:53687091200}") long maxAttachmentBytes,
                               @Value("${platform.migration.blob.session-attempts:3}") int maxSessionAttempts,
                               @Value("${platform.migration.blob.verify-poll:PT5S}") Duration verifyPoll,
                               @Value("${platform.migration.blob.verify-timeout:PT6H}") Duration verifyTimeout) {
        this.wiki = wiki;
        this.ledger = ledger;
        this.staging = staging;
        this.metrics = metrics;
        this.maxAttachmentBytes = maxAttachmentBytes;
        this.maxSessionAttempts = maxSessionAttempts;
        this.verifyPoll = verifyPoll;
        this.verifyTimeout = verifyTimeout;
    }

    public long maxAttachmentBytes() {
        return maxAttachmentBytes;
    }

    /** 원본의 크기·지문·형식. spool이 null이면 원본을 다시 읽어 보낸다. */
    public record Staged(long size, String sha256, String contentType, Path spool) {
        public BlobSource source(BlobSource original) {
            return spool == null ? original : new FileBlobSource(spool);
        }
    }

    /** 위키에 확정된 첨부. */
    public record Uploaded(long attachmentId, String inlineUrl, String downloadUrl, String outcome, long size,
                           String sha256) {
    }

    // -- 1단계: 스테이징 ----------------------------------------------------

    /**
     * 원본을 읽어 지문을 알아 둔다. 이미 지문이 원장에 있고(스풀이 필요한 원본이면 스풀도 남아 있으면) 다시 읽지 않는다.
     */
    public Staged stage(long jobId, long blobId, BlobSource source, Long declaredSize) {
        BlobLedger.BlobRow row = ledger.find(jobId, blobId)
                .orElseThrow(() -> MigrationStageException.permanent(SOURCE_GONE));
        return stage(row, source, declaredSize);
    }

    /** 이미 읽은 원장 행으로(Codex 64 #14 — 첨부마다 같은 행을 다시 찾지 않는다). */
    public Staged stage(BlobLedger.BlobRow row, BlobSource source, Long declaredSize) {
        long jobId = row.jobId();
        long blobId = row.id();
        if (declaredSize != null && declaredSize > maxAttachmentBytes) {
            throw MigrationStageException.permanent(TOO_LARGE);
        }
        Path spool = spoolPath(jobId, blobId);
        if (row.staged()) {
            if (source.repeatable()) {
                // 지문은 실측 바이트의 것이므로 크기도 실측값(63 P2) — 원본이 알려 준 크기와 다르면 재시도가 틀린
                // Content-Length·파트 경계로 보내 끝없이 실패한다.
                Long size = row.stagedSize() != null ? row.stagedSize() : row.declaredSize();
                return new Staged(size == null ? -1 : size, row.actualSha256(), row.mediaType(), null);
            }
            if (Files.exists(spool)) {
                return new Staged(sizeOf(spool), row.actualSha256(), row.mediaType(), spool);
            }
        }
        Staged staged = source.repeatable() ? hashPass(source) : spoolTo(source, spool, declaredSize);
        ledger.markStaged(jobId, blobId, staged.size(), staged.sha256(), staged.contentType());
        return staged;
    }

    /** 스풀을 지운다(확정 뒤 또는 포기할 때). */
    public void discard(long jobId, long blobId) {
        Path spool = spoolPath(jobId, blobId);
        try {
            long size = Files.exists(spool) ? Files.size(spool) : 0;
            if (Files.deleteIfExists(spool)) {
                staging.track(-size);
            }
        } catch (IOException e) {
            log.warn("스풀 파일을 지우지 못했다: job={} blob={}", jobId, blobId);
        }
    }

    public Path spoolPath(long jobId, long blobId) {
        return staging.dir().resolve("blobs").resolve(String.valueOf(jobId)).resolve(blobId + ".bin");
    }

    private Staged hashPass(BlobSource source) {
        try (InputStream in = source.open(0)) {
            MessageDigest digest = sha256();
            BufferedInputStream buffered = new BufferedInputStream(in, BUFFER);
            buffered.mark(64);
            byte[] head = buffered.readNBytes(32);
            buffered.reset();
            String type = MigrationMediaTypes.detect(new java.io.ByteArrayInputStream(head));
            long size = copy(new DigestInputStream(buffered, digest), OutputStream.nullOutputStream(), maxAttachmentBytes);
            return new Staged(size, hex(digest), type, null);
        } catch (IOException e) {
            throw MigrationStageException.retryable("ATTACHMENT_SOURCE_UNAVAILABLE");
        }
    }

    /** 크기를 모르는 스풀은 이만큼씩 자리를 늘려 잡는다. */
    static final long RESERVE_CHUNK = 64L * 1024 * 1024;
    /** 스테이징이 꽉 찼다 — 시도 수를 쓰지 않고 기다린다. */
    public static final String STAGING_FULL = "STAGING_FULL";
    /** 첨부 하나가 스테이징 상한(MIGRATION_STAGING_MAX_BYTES)보다 크다 — 상한을 늘려야 옮길 수 있다. */
    public static final String EXCEEDS_STAGING = "ATTACHMENT_EXCEEDS_STAGING";

    /**
     * 반복 읽기가 안 되는 원본을 스테이징에 받는다. 쓰기 <b>전에</b> 자리를 잡는다(64 #6) — 크기를 알면 그만큼,
     * 모르면 64MiB씩 늘려 가며 매번 상한·디스크 여유를 본다. 자리가 없으면 쓰던 것을 지우고 THROTTLED로 미룬다.
     */
    private Staged spoolTo(BlobSource source, Path spool, Long declaredSize) {
        if (declaredSize != null && declaredSize > staging.maxBytes()) {
            // 스테이징 상한보다 큰 파일은 기다려도 들어갈 수 없다 — 무한 대기 대신 그 첨부만 실패로.
            throw MigrationStageException.permanent(EXCEEDS_STAGING);
        }
        long reserved = declaredSize != null && declaredSize > 0 ? declaredSize : RESERVE_CHUNK;
        if (!staging.tryReserve(reserved)) {
            throw MigrationStageException.throttled(STAGING_FULL, Duration.ofMinutes(1));
        }
        Path temp = spool.resolveSibling(spool.getFileName() + ".part");
        boolean done = false;
        try {
            Files.createDirectories(spool.getParent());
            MessageDigest digest = sha256();
            long size = 0;
            String type;
            try (InputStream in = source.open(0); OutputStream out = Files.newOutputStream(temp)) {
                BufferedInputStream buffered = new BufferedInputStream(in, BUFFER);
                buffered.mark(64);
                byte[] head = buffered.readNBytes(32);
                buffered.reset();
                type = MigrationMediaTypes.detect(new java.io.ByteArrayInputStream(head));
                DigestInputStream digesting = new DigestInputStream(buffered, digest);
                byte[] buffer = new byte[BUFFER];
                int read;
                while ((read = digesting.read(buffer)) != -1) {
                    size += read;
                    if (size > maxAttachmentBytes) {
                        throw MigrationStageException.permanent(TOO_LARGE);
                    }
                    if (size > staging.maxBytes()) {
                        throw MigrationStageException.permanent(EXCEEDS_STAGING);
                    }
                    while (size > reserved) {
                        if (!staging.tryReserve(RESERVE_CHUNK)) {
                            throw MigrationStageException.throttled(STAGING_FULL, Duration.ofMinutes(1));
                        }
                        reserved += RESERVE_CHUNK;
                    }
                    out.write(buffer, 0, read);
                }
            }
            Files.move(temp, spool, StandardCopyOption.REPLACE_EXISTING);
            staging.track(size);
            done = true;
            metrics.bytes("source_in", size);
            return new Staged(size, hex(digest), type, spool);
        } catch (IOException e) {
            throw MigrationStageException.retryable("ATTACHMENT_SPOOL_FAILED");
        } finally {
            staging.release(reserved);
            if (!done) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // 정비 루프의 스풀 청소가 오래된 .part를 지운다
                }
            }
        }
    }

    // -- 2단계: 위키로 ------------------------------------------------------

    /**
     * 문서에 첨부를 확정한다. 이미 확정된 행이면 원장의 결과를 그대로 돌려준다(재전송 없음).
     */
    public Uploaded upload(long jobId, long blobId, long actorId, long pageId, String importKey, String filename,
                           Staged staged, BlobSource original, boolean deferIndexing) {
        BlobLedger.BlobRow row = ledger.find(jobId, blobId)
                .orElseThrow(() -> MigrationStageException.permanent(SOURCE_GONE));
        return upload(row, actorId, pageId, importKey, filename, staged, original, deferIndexing);
    }

    /** 이미 읽은 원장 행으로(같은 단계 안에서 막 읽은 행 — 확정 여부·세션 시도 수만 본다). */
    public Uploaded upload(BlobLedger.BlobRow row, long actorId, long pageId, String importKey, String filename,
                           Staged staged, BlobSource original, boolean deferIndexing) {
        long jobId = row.jobId();
        long blobId = row.id();
        if (row.completed()) {
            return new Uploaded(row.targetAttachmentId(), row.inlineUrl(), row.downloadUrl(), row.outcome(),
                    row.transferredBytes(), row.actualSha256());
        }
        BlobSource source = staged.source(original);
        long size = staged.size() >= 0 ? staged.size() : sizeOrThrow(source);
        WikiUploadClient.Info info = wiki.info(actorId);
        WikiUploadClient.Attachment attachment;
        if (info.legacy()) {
            throw MigrationStageException.permanent("WIKI_UPLOAD_API_UNSUPPORTED");
        }
        if (size > info.maxAttachmentBytes() || size > maxAttachmentBytes) {
            throw MigrationStageException.permanent(TOO_LARGE);
        }
        if (size > 0 && size <= info.rawMaxBytes()) {
            attachment = uploadRaw(actorId, pageId, importKey, filename, size, staged.sha256(), source, deferIndexing);
        } else {
            attachment = uploadSession(jobId, blobId, actorId, pageId, importKey, filename, staged, size, source, info,
                    deferIndexing, row.sessionAttempts());
        }
        if (attachment.sizeBytes() != null && attachment.sizeBytes() != size) {
            throw MigrationStageException.retryable(SIZE_MISMATCH);
        }
        if (attachment.sha256() != null && !attachment.sha256().equalsIgnoreCase(staged.sha256())) {
            throw MigrationStageException.retryable(WikiUploadClient.INTEGRITY);
        }
        ledger.complete(jobId, blobId, attachment.attachmentId(), attachment.inlineUrl(), attachment.downloadUrl(),
                attachment.outcome(), size, staged.sha256(), Instant.now());
        metrics.bytes("wiki_out", size);
        if (staged.spool() != null) {
            discard(jobId, blobId);
        }
        return new Uploaded(attachment.attachmentId(), attachment.inlineUrl(), attachment.downloadUrl(),
                attachment.outcome(), size, staged.sha256());
    }

    private WikiUploadClient.Attachment uploadRaw(long actorId, long pageId, String importKey, String filename, long size,
                                                  String sha256, BlobSource source, boolean deferIndexing) {
        for (int attempt = 1; ; attempt++) {
            try {
                return wiki.uploadRaw(actorId, pageId, importKey, filename, size, sha256, deferIndexing,
                        opener(source, 0, size));
            } catch (MigrationStageException e) {
                if (WikiUploadClient.INTEGRITY.equals(e.getCode()) && attempt < 2) {
                    continue; // 전송 손상 — 한 번 다시 보낸다
                }
                throw e;
            }
        }
    }

    private WikiUploadClient.Attachment uploadSession(long jobId, long blobId, long actorId, long pageId,
                                                      String importKey, String filename, Staged staged, long size,
                                                      BlobSource source, WikiUploadClient.Info info,
                                                      boolean deferIndexing, int priorAttempts) {
        String requestedMode = presignReachable(info) ? null : "proxy";
        String previous = ledger.find(jobId, blobId).map(BlobLedger.BlobRow::uploadSessionId).orElse(null);
        int attempts = priorAttempts;
        while (true) {
            WikiUploadClient.Session session = wiki.begin(actorId, importKey, pageId, filename, staged.contentType(),
                    size, staged.sha256(), requestedMode, deferIndexing);
            if ("COMPLETED".equals(session.status()) && session.attachment() != null) {
                return session.attachment();
            }
            boolean fresh = session.uploadId() != null && !session.uploadId().equals(previous);
            if (fresh) {
                if (attempts >= maxSessionAttempts) {
                    throw MigrationStageException.permanent(UPLOAD_FAILED);
                }
                attempts++;
            }
            ledger.bindSession(jobId, blobId, session.uploadId(), fresh);
            previous = session.uploadId();
            try {
                return sendAndComplete(jobId, blobId, actorId, session, source, info);
            } catch (RestartSession restart) {
                log.warn("업로드 세션을 새로 연다: job={} blob={} 이유={}", jobId, blobId, restart.getMessage());
                ledger.noteError(jobId, blobId, restart.getMessage());
                previous = null; // 다음 begin이 돌려주는 세션은 새것이다
            }
        }
    }

    /** 파트 "쓰는 중" 409 재전송 상한 — 위키 파트 잠금 기한(15분)을 넘길 만큼. */
    static final int PART_BUSY_MAX_WAITS = 20;
    /** presigned 세션은 파트가 위키를 지나지 않으므로 이 간격마다 세션을 조회해 만료를 연장한다(E-2.3). */
    static volatile Duration presignedPoll = Duration.ofMinutes(10); // 테스트가 줄인다

    static Duration partBusyDelay(int waits) {
        long seconds = Math.min(60, 1L << Math.min(waits, 6));
        return Duration.ofSeconds(seconds);
    }

    private static void sleepQuietly(Duration delay) {
        try {
            Thread.sleep(delay.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // lease를 잃었다 — 다음 checkInterrupted가 멈춘다
        }
    }

    /** 세션을 버리고 같은 키로 새로 시작해야 한다(UPLOAD_GONE·전체 무결성 실패). */
    private static final class RestartSession extends RuntimeException {
        RestartSession(String reason) {
            super(reason, null, false, false);
        }
    }

    private WikiUploadClient.Attachment sendAndComplete(long jobId, long blobId, long actorId,
                                                        WikiUploadClient.Session session, BlobSource source,
                                                        WikiUploadClient.Info info) {
        String uploadId = session.uploadId();
        long partSize = session.partSizeBytes();
        Set<Integer> received = new HashSet<>(session.receivedParts());
        Map<Integer, WikiUploadClient.Target> targets = new LinkedHashMap<>();
        session.targets().forEach(t -> targets.put(t.partNumber(), t));
        Map<Integer, String[]> sent = new LinkedHashMap<>(); // partNumber → {sha256, etag}
        for (BlobLedger.PartRow part : ledger.parts(jobId, blobId)) {
            if (received.contains(part.partNumber())) {
                sent.put(part.partNumber(), new String[]{part.sha256(), part.etag()});
            }
        }
        long lastPoll = System.nanoTime();
        for (int round = 0; ; round++) {
            for (int n = 1; n <= session.partCount(); n++) {
                if (received.contains(n)) {
                    continue;
                }
                checkInterrupted();
                if (System.nanoTime() - lastPoll >= presignedPoll.toNanos()
                        && targets.values().stream().anyMatch(t -> !t.proxy())) {
                    // presigned 업로드가 길어지면 세션 TTL이 끊기지 않게 조회로 연장한다(위키는 저장소 파트를 보면 연장).
                    wiki.get(actorId, uploadId);
                    lastPoll = System.nanoTime();
                }
                long offset = (n - 1) * partSize;
                long length = Math.min(partSize, session.sizeBytes() - offset);
                String partSha = hashRange(source, offset, length);
                WikiUploadClient.Target target = targets.get(n);
                if (target == null || expired(target)) {
                    refillTargets(actorId, uploadId, n, session.partCount(), received, targets, false);
                    target = targets.get(n);
                }
                WikiUploadClient.PartAck ack = sendPart(jobId, blobId, actorId, uploadId, target, n, offset, length,
                        partSha, source, info, targets);
                received.add(n);
                sent.put(n, new String[]{partSha, ack.etag()});
                ledger.recordPart(jobId, blobId, n, offset, length, ack.etag(), partSha, offset + length);
                metrics.bytes("wiki_part_out", length);
            }
            List<WikiUploadClient.CompletedPart> parts = new ArrayList<>();
            for (int n = 1; n <= session.partCount(); n++) {
                String[] p = sent.get(n);
                parts.add(new WikiUploadClient.CompletedPart(n, p == null ? null : p[0], p == null ? null : p[1]));
            }
            WikiUploadClient.Session done;
            try {
                done = wiki.complete(actorId, uploadId, parts);
            } catch (MigrationStageException e) {
                if (WikiUploadClient.CONFLICT.equals(e.getCode())) {
                    WikiUploadClient.Session now = wiki.get(actorId, uploadId);
                    if (now.gone() || "FAILED".equals(now.status()) || "ABORTED".equals(now.status())) {
                        throw new RestartSession(now.gone() ? "UPLOAD_GONE" : now.status());
                    }
                    if ("OPEN".equals(now.status()) && round < 3) {
                        // 빠진 파트가 있다 — 위키 목록 기준으로 다시 보낸다.
                        received = new HashSet<>(now.receivedParts());
                        now.targets().forEach(t -> targets.put(t.partNumber(), t));
                        continue;
                    }
                }
                if (WikiUploadClient.INTEGRITY.equals(e.getCode())) {
                    throw new RestartSession("INTEGRITY");
                }
                throw e;
            }
            return awaitVerified(actorId, uploadId, done);
        }
    }

    private WikiUploadClient.PartAck sendPart(long jobId, long blobId, long actorId, String uploadId,
                                              WikiUploadClient.Target target, int n, long offset, long length,
                                              String partSha, BlobSource source, WikiUploadClient.Info info,
                                              Map<Integer, WikiUploadClient.Target> targets) {
        boolean resentOnce = false;
        boolean refreshed = false;
        int busyWaits = 0;
        while (true) {
            checkInterrupted();
            try {
                return wiki.putPart(actorId, target, length, partSha, info.presignOrigin(), opener(source, offset, length));
            } catch (MigrationStageException e) {
                String code = e.getCode();
                if (WikiUploadClient.CONFLICT.equals(code)) {
                    WikiUploadClient.Session now = wiki.get(actorId, uploadId);
                    if ("OPEN".equals(now.status()) && !now.gone() && busyWaits < PART_BUSY_MAX_WAITS) {
                        // 세션은 살아 있는데 파트 PUT이 409 — 위키가 그 파트를 다른 요청이 쓰는 중이다(파트 잠금,
                        // E-2.3). UPLOAD_GONE과 다르다: 시도 수를 쓰지 않고 잠시 뒤 같은 파트를 다시 보낸다.
                        busyWaits++;
                        sleepQuietly(partBusyDelay(busyWaits));
                        continue;
                    }
                    throw new RestartSession(now.gone() ? "UPLOAD_GONE" : "SESSION_" + now.status());
                }
                if (WikiUploadClient.INTEGRITY.equals(code) && !resentOnce) {
                    resentOnce = true;
                    continue;
                }
                if (WikiUploadClient.STORAGE_UNREACHABLE.equals(code)) {
                    // presigned 대상에 닿지 못했다 — 이 파트만 위키 중계로 보낸다(E-2.3 ?mode=proxy).
                    markPresignUnreachable(info);
                    target = wiki.targets(actorId, uploadId, List.of(n), true).get(0);
                    continue;
                }
                if (WikiUploadClient.STORAGE_SIGNATURE.equals(code) && !refreshed) {
                    refreshed = true;
                    target = wiki.targets(actorId, uploadId, List.of(n), false).get(0);
                    targets.put(n, target);
                    continue;
                }
                throw e;
            }
        }
    }

    private void refillTargets(long actorId, String uploadId, int from, int partCount, Set<Integer> received,
                               Map<Integer, WikiUploadClient.Target> targets, boolean proxy) {
        List<Integer> numbers = new ArrayList<>();
        for (int n = from; n <= partCount && numbers.size() < 100; n++) {
            if (!received.contains(n)) {
                numbers.add(n);
            }
        }
        wiki.targets(actorId, uploadId, numbers, proxy).forEach(t -> targets.put(t.partNumber(), t));
    }

    private WikiUploadClient.Attachment awaitVerified(long actorId, String uploadId, WikiUploadClient.Session session) {
        long deadline = System.nanoTime() + verifyTimeout.toNanos();
        WikiUploadClient.Session current = session;
        while (true) {
            if ("COMPLETED".equals(current.status()) && current.attachment() != null) {
                return current.attachment();
            }
            if ("FAILED".equals(current.status()) || "ABORTED".equals(current.status())) {
                throw new RestartSession(current.gone() ? "UPLOAD_GONE" : "VERIFY_" + current.status());
            }
            if (System.nanoTime() > deadline) {
                throw MigrationStageException.retryable("WIKI_UPLOAD_VERIFY_TIMEOUT");
            }
            try {
                Thread.sleep(verifyPoll.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw MigrationStageException.retryable(WikiImportCodes.UNAVAILABLE);
            }
            current = wiki.get(actorId, uploadId);
        }
    }

    // -- 보조 ---------------------------------------------------------------

    /** presignOrigin에 TCP로 닿는가(5분 캐시). 안 닿으면 세션을 proxy로 연다. */
    public boolean presignReachable(WikiUploadClient.Info info) {
        if (info.presignOrigin() == null || !info.uploadModes().contains("presigned")
                || !wiki.presignAllowed(info.presignOrigin())) {
            // 허용 목록(MIGRATION_WIKI_PRESIGN_ORIGINS) 밖이면 TCP 탐침도 보내지 않고 proxy로 연다(63 P1).
            return false;
        }
        long[] cached = presignReach.get(info.presignOrigin());
        if (cached != null && System.nanoTime() - cached[0] < Duration.ofMinutes(5).toNanos()) {
            return cached[1] == 1;
        }
        boolean ok;
        try {
            URI uri = URI.create(info.presignOrigin());
            int port = uri.getPort() > 0 ? uri.getPort() : ("https".equals(uri.getScheme()) ? 443 : 80);
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(uri.getHost(), port), 3_000);
                ok = true;
            }
        } catch (IOException | IllegalArgumentException e) {
            ok = false;
        }
        presignReach.put(info.presignOrigin(), new long[]{System.nanoTime(), ok ? 1 : 0});
        return ok;
    }

    private void markPresignUnreachable(WikiUploadClient.Info info) {
        if (info.presignOrigin() != null) {
            presignReach.put(info.presignOrigin(), new long[]{System.nanoTime(), 0});
        }
    }

    private static boolean expired(WikiUploadClient.Target target) {
        return target.expiresAt() != null && target.expiresAt().isBefore(Instant.now().plusSeconds(30));
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw MigrationStageException.retryable("WORKER_LEASE_LOST");
        }
    }

    private static Supplier<InputStream> opener(BlobSource source, long offset, long length) {
        return () -> {
            try {
                return new BoundedInputStream(source.open(offset), length);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
    }

    private static String hashRange(BlobSource source, long offset, long length) {
        try (InputStream in = new BoundedInputStream(source.open(offset), length)) {
            MessageDigest digest = sha256();
            byte[] buffer = new byte[BUFFER];
            long total = 0;
            int n;
            while ((n = in.read(buffer)) > 0) {
                digest.update(buffer, 0, n);
                total += n;
            }
            if (total != length) {
                throw MigrationStageException.retryable(SIZE_MISMATCH);
            }
            return hex(digest);
        } catch (IOException e) {
            throw MigrationStageException.retryable("ATTACHMENT_SOURCE_UNAVAILABLE");
        }
    }

    private static long copy(InputStream in, OutputStream out, long limit) throws IOException {
        byte[] buffer = new byte[BUFFER];
        long total = 0;
        int n;
        while ((n = in.read(buffer)) > 0) {
            total += n;
            if (total > limit) {
                throw MigrationStageException.permanent(TOO_LARGE);
            }
            out.write(buffer, 0, n);
        }
        return total;
    }

    private static long sizeOf(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            throw MigrationStageException.permanent(SOURCE_GONE);
        }
    }

    private static long sizeOrThrow(BlobSource source) {
        Long size = source.size();
        if (size == null) {
            throw MigrationStageException.permanent(SIZE_MISMATCH);
        }
        return size;
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String hex(MessageDigest digest) {
        return HexFormat.of().formatHex(digest.digest());
    }

    /** 길이 제한 스트림 — 파트 하나만 읽는다. */
    static final class BoundedInputStream extends FilterInputStream {
        private long remaining;

        BoundedInputStream(InputStream in, long length) {
            super(in);
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int b = super.read();
            if (b >= 0) {
                remaining--;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int n = super.read(b, off, (int) Math.min(len, remaining));
            if (n > 0) {
                remaining -= n;
            }
            return n;
        }
    }
}
