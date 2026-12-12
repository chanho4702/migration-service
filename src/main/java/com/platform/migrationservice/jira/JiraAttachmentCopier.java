package com.platform.migrationservice.jira;

import com.platform.migrationservice.migration.staging.StagingVolume;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 첨부 하나를 원본 → 스테이징 파일 → WorkTrack으로 흘려 보낸다. 메모리에는 버퍼 하나만 둔다.
 *
 * 파일을 한 번 거치는 이유: WorkTrack은 크기와 sha256을 먼저 받아야 대조할 수 있고, 다시 보낼 때 원본을 또 부르지 않는다.
 * 파일은 끝나면(실패해도) 바로 지운다 — 재개는 "이미 옮긴 첨부인가"를 WorkTrack에 물어서 한다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
class JiraAttachmentCopier {

    private static final int BUFFER = 64 * 1024;

    private final JiraClient jira;
    private final AlmImportClient alm;
    private final StagingVolume staging;
    private final JiraImportProperties properties;
    /** 진행 중인 내려받기 — 응답이 멎으면 닫아 워커가 영원히 붙들리지 않게 한다. */
    private final Map<InputStream, AtomicLong> downloads = new ConcurrentHashMap<>();

    record Source(String id, String filename, long size, String importKey, long authorId, String authorName, Instant createdAt) {
    }

    int maxAttempts() {
        return properties.maxAttempts();
    }

    AlmImportClient.Attachment copy(JiraCredentials credentials, AlmImportClient.Scope scope, long issueId, Source source,
                                    long jobId) {
        long limit = staging.maxBytes() - staging.controlHeadroom();
        if (source.size() > limit) {
            throw new AlmImportClient.RejectedException(JiraCodes.STAGING_FULL, "이관 임시 저장 상한("
                    + JiraIssueImporter.human(limit) + ")보다 큽니다");
        }
        if (!staging.tryReserve(source.size())) {
            throw MigrationStageException.deferred(JiraCodes.STAGING_FULL, Duration.ofMinutes(1));
        }
        Path file = null;
        try {
            file = Files.createTempFile(staging.ensureDir(Path.of("jira", String.valueOf(jobId))), "a", ".part");
            String sha256 = download(credentials, source, file);
            Path spooled = file;
            return alm.putAttachment(scope, issueId, new AlmImportClient.Upload(source.importKey(), source.filename(),
                    source.size(), sha256, source.authorId(), source.authorName(), source.createdAt(), () -> open(spooled)));
        } catch (IOException e) {
            throw MigrationStageException.retryable(JiraCodes.STAGING_FULL);
        } finally {
            delete(file);
            staging.release(source.size());
        }
    }

    private String download(JiraCredentials credentials, Source source, Path file) throws IOException {
        MessageDigest digest = sha256();
        long total = 0;
        AtomicLong progress = new AtomicLong(System.nanoTime());
        try (InputStream in = jira.attachment(credentials, source.id(), source.filename());
             OutputStream out = Files.newOutputStream(file)) {
            downloads.put(in, progress);
            try {
                byte[] buffer = new byte[BUFFER];
                while (true) {
                    int read;
                    try {
                        read = in.read(buffer);
                    } catch (IOException e) {
                        throw MigrationStageException.retryable(JiraCodes.UNAVAILABLE);
                    }
                    if (read < 0) {
                        break;
                    }
                    total += read;
                    if (total > source.size()) {
                        // 예약한 자리보다 많이 쓰지 않는다. 로그인 화면이 대신 온 경우도 여기서 걸린다
                        throw MigrationStageException.retryable(JiraCodes.SIZE_MISMATCH);
                    }
                    out.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    progress.set(System.nanoTime());
                }
            } finally {
                downloads.remove(in);
            }
        }
        if (total != source.size()) {
            throw MigrationStageException.retryable(JiraCodes.SIZE_MISMATCH);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /** 읽기 제한 시간 동안 한 바이트도 안 온 내려받기를 닫는다. 하트비트 스레드가 부른다. */
    void closeStalled() {
        long now = System.nanoTime();
        downloads.forEach((in, progress) -> {
            if (now - progress.get() > properties.readTimeout().toNanos()) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // 읽는 쪽이 같은 오류를 받는다
                }
            }
        });
    }

    /** 프로세스가 죽어 남은 파일을 지운다. 여섯 시간 넘게 안 바뀐 것만 — 다른 노드가 쓰는 파일일 수 있다. */
    void sweep() {
        Path root = staging.dir().resolve("jira");
        if (!Files.isDirectory(root)) {
            return;
        }
        Instant old = Instant.now().minus(Duration.ofHours(6));
        try (DirectoryStream<Path> jobs = Files.newDirectoryStream(root)) {
            for (Path job : jobs) {
                try (DirectoryStream<Path> files = Files.newDirectoryStream(job, "*.part")) {
                    for (Path file : files) {
                        if (Files.getLastModifiedTime(file).toInstant().isBefore(old)) {
                            delete(file);
                        }
                    }
                }
            }
        } catch (IOException e) {
            log.warn("Jira 이관 임시 파일을 정리하지 못했다: {}", e.getClass().getSimpleName());
        }
    }

    private static InputStream open(Path file) {
        try {
            return Files.newInputStream(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void delete(Path file) {
        try {
            if (file != null) {
                Files.deleteIfExists(file);
            }
        } catch (IOException e) {
            log.warn("Jira 이관 임시 파일을 지우지 못했다 — 나중에 정리한다");
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
