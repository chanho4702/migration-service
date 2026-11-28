package com.platform.migrationservice.migration;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.platform.migrationservice.migration.model.MigrationPayload;
import com.platform.migrationservice.migration.model.MigrationPayloadKind;
import com.platform.migrationservice.migration.repository.MigrationPayloadRepository;
import com.platform.migrationservice.migration.staging.StagingVolume;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 단계 산출물의 유일한 입출구(감사 S-09).
 *
 * <p>본문은 DB TEXT가 아니라 스테이징 볼륨의 {@code payloads/{job}/{itemId/1000}/{itemId}.{kind}.gz}
 * 파일(gzip)이고, DB {@code migration_payload}에는 참조·크기·SHA-256만 둔다. 300만 페이지 × 페이지당
 * 약 250KB(스냅샷·IR·MD·이력)가 migrationdb TOAST에 750GB로 쌓이던 것을 막는다. 옛 행(V3 이전)의 인라인
 * body는 그대로 읽힌다.
 *
 * <p>보존: 항목이 DONE이 되면 {@link #purgeOnDone}가 SNAPSHOT·IR·HISTORY·COMMENTS·MEDIA_MANIFEST를 지운다.
 * MARKDOWN은 링크 정리가 쓰므로 잡 마감 + 7일 뒤 정비 루프가 {@link #purgeJob}으로 지운다.
 *
 * <p>handler가 worker 트랜잭션 밖에서 부르므로 DB 쓰기는 스스로 REQUIRES_NEW로 감싼다.
 */
@Component
@Slf4j
public class MigrationPayloadStore {

    /** 앞 단계가 남겼어야 할 산출물이 없다. 재시도해도 나아지지 않으므로 비재시도 실패다. */
    public static final String PAYLOAD_MISSING = "MIGRATION_PAYLOAD_MISSING";

    /** 잡 산출물 정리 한 묶음. */
    static final int PURGE_BATCH = 1_000;

    /** DONE 때 지우는 종류. MARKDOWN은 링크 정리가 끝날 때까지 남긴다. */
    public static final List<MigrationPayloadKind> TRANSIENT = List.of(MigrationPayloadKind.SNAPSHOT,
            MigrationPayloadKind.IR, MigrationPayloadKind.HISTORY, MigrationPayloadKind.COMMENTS,
            MigrationPayloadKind.MEDIA_MANIFEST);

    private final MigrationPayloadRepository payloads;
    private final JdbcTemplate jdbc;
    private final StagingVolume staging;
    private final Cache<Long, Long> jobOfItem = Caffeine.newBuilder().maximumSize(100_000).build();

    public MigrationPayloadStore(MigrationPayloadRepository payloads, JdbcTemplate jdbc, StagingVolume staging) {
        this.payloads = payloads;
        this.jdbc = jdbc;
        this.staging = staging;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void write(long itemId, MigrationPayloadKind kind, String body) {
        write(jobOf(itemId), itemId, kind, body);
    }

    /**
     * 잡을 아는 호출자(단계 handler)는 이쪽 — 항목의 잡을 원장에서 다시 찾지 않는다. 파티션 원장에서 id만으로 찾으면
     * 모든 잡 파티션의 id 인덱스를 훑는다(Codex 60 P2).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void write(long jobId, long itemId, MigrationPayloadKind kind, String body) {
        if (body == null) {
            throw new IllegalArgumentException("body is required");
        }
        String ref = refFor(jobId, itemId, kind);
        long size = writeFile(ref, body);
        String checksum = MigrationPayload.sha256(body);
        Optional<MigrationPayload> existing = payloads.findByItemIdAndKind(itemId, kind);
        if (existing.isPresent()) {
            existing.get().replaceStored(ref, size, checksum);
            payloads.save(existing.get());
            return;
        }
        try {
            payloads.saveAndFlush(MigrationPayload.stored(itemId, kind, ref, size, checksum));
        } catch (DataIntegrityViolationException e) {
            // 같은 item을 두 시도가 동시에 처리했다. 같은 파일 경로라 뒤늦은 쪽은 덮어쓰기로 수렴한다.
            payloads.findByItemIdAndKind(itemId, kind).orElseThrow(() -> e).replaceStored(ref, size, checksum);
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Optional<StoredPayload> read(long itemId, MigrationPayloadKind kind) {
        return payloads.findByItemIdAndKind(itemId, kind).map(row -> {
            String body = row.getBody() != null ? row.getBody() : readFile(row.getStorageRef());
            return new StoredPayload(body, row.getChecksum(), row.getCreatedAt());
        });
    }

    public StoredPayload require(long itemId, MigrationPayloadKind kind) {
        return read(itemId, kind).orElseThrow(() -> {
            log.warn("앞 단계 산출물이 없다: item={} kind={}", itemId, kind);
            return MigrationStageException.permanent(PAYLOAD_MISSING);
        });
    }

    /** 항목이 끝났다 — 다시 쓸 일이 없는 중간 산출물을 지운다. 실패는 삼킨다(정비 루프가 잡 단위로 다시 지운다). */
    public void purgeOnDone(long jobId, long itemId) {
        purge(jobId, List.of(itemId), TRANSIENT);
    }

    /** 잡의 산출물 전부(MARKDOWN 포함)를 지운다. 지운 행 수. */
    public int purgeJob(long jobId) {
        // 묶음마다 DELETE … RETURNING — 잡의 ref 전체를 힙에 올리지 않고(300만 문서 × 여러 종류), 한 트랜잭션이 수백만
        // 행을 잠그지도 않는다(Codex 64 #8). 파일은 DB 행이 지워진 뒤 지운다(행 없는 파일은 아래 디렉터리 정리가 치운다).
        int rows = 0;
        while (true) {
            List<String> refs = jdbc.queryForList("""
                    DELETE FROM migration_payload WHERE id IN (
                        SELECT id FROM migration_payload WHERE job_id = ? LIMIT ?)
                    RETURNING storage_ref
                    """, String.class, jobId, PURGE_BATCH);
            if (refs.isEmpty()) {
                break;
            }
            rows += refs.size();
            for (String ref : refs) {
                if (ref != null) {
                    deleteFile(ref);
                }
            }
            if (refs.size() < PURGE_BATCH) {
                break;
            }
        }
        try {
            deleteTree(staging.dir().resolve("payloads").resolve(String.valueOf(jobId)));
        } catch (IOException e) {
            log.warn("잡 산출물 디렉터리를 지우지 못했다: job={}", jobId);
        }
        return rows;
    }

    private void purge(long jobId, Collection<Long> itemIds, List<MigrationPayloadKind> kinds) {
        try {
            String[] kindNames = kinds.stream().map(Enum::name).toArray(String[]::new);
            Long[] ids = itemIds.toArray(Long[]::new);
            List<String> refs = jdbc.query(con -> {
                var ps = con.prepareStatement("""
                        DELETE FROM migration_payload
                         WHERE job_id = ? AND item_id = ANY(?) AND kind = ANY(?)
                        RETURNING storage_ref
                        """);
                ps.setLong(1, jobId);
                ps.setArray(2, con.createArrayOf("bigint", ids));
                ps.setArray(3, con.createArrayOf("text", kindNames));
                return ps;
            }, (rs, n) -> rs.getString(1));
            for (String ref : refs) {
                if (ref != null) {
                    deleteFile(ref);
                }
            }
        } catch (RuntimeException e) {
            log.warn("산출물 정리 실패 — 정비 루프가 다시 지운다: job={}", jobId, e);
        }
    }

    private long jobOf(long itemId) {
        Long cached = jobOfItem.getIfPresent(itemId);
        if (cached != null) {
            return cached;
        }
        List<Long> rows = jdbc.queryForList("SELECT job_id FROM migration_item WHERE id = ?", Long.class, itemId);
        if (rows.isEmpty()) {
            throw MigrationStageException.permanent(PAYLOAD_MISSING);
        }
        jobOfItem.put(itemId, rows.get(0));
        return rows.get(0);
    }

    /** 스테이징이 꽉 찼다 — 산출물을 쓰지 않고 시도 수 없이 미룬다. */
    public static final String STAGING_FULL = "STAGING_FULL";

    static String refFor(long jobId, long itemId, MigrationPayloadKind kind) {
        return "payloads/" + jobId + "/" + (itemId / 1000) + "/" + itemId + "." + kind.name().toLowerCase() + ".gz";
    }

    private long writeFile(String ref, String body) {
        Path target = staging.dir().resolve(ref).normalize();
        byte[] raw = body.getBytes(StandardCharsets.UTF_8);
        // 쓰기 전에 자리를 잡는다(72 #6) — gzip 결과의 상한(원문 + 헤더·블록 여유)만큼. 자리가 없으면 쓰지 않고 미룬다.
        long reserve = raw.length + raw.length / 1000 + 1024;
        if (!staging.tryReserveControl(reserve)) { // 제어 산출물은 첨부가 못 쓰는 머리 몫까지(Codex 77)
            throw MigrationStageException.throttled(STAGING_FULL, java.time.Duration.ofMinutes(1));
        }
        try {
            Files.createDirectories(target.getParent());
            long previous = Files.exists(target) ? Files.size(target) : 0;
            Path tmp = Files.createTempFile(target.getParent(), ".payload", ".tmp");
            try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(tmp), 64 * 1024)) {
                out.write(raw);
            }
            long size = Files.size(tmp);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            staging.track(size - previous);
            return size;
        } catch (IOException e) {
            // 볼륨이 찼거나 권한이 없다 — 재시도 가능한 실패로 올린다(디스크가 비면 이어 간다).
            throw new MigrationStageException("MIGRATION_PAYLOAD_WRITE_FAILED", true, e);
        } finally {
            staging.release(reserve);
        }
    }

    private String readFile(String ref) {
        Path target = staging.dir().resolve(ref).normalize();
        if (!Files.exists(target)) {
            log.warn("산출물 파일이 없다: {}", ref);
            throw MigrationStageException.permanent(PAYLOAD_MISSING);
        }
        try (InputStream in = new GZIPInputStream(Files.newInputStream(target), 64 * 1024)) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            in.transferTo(buffer);
            return buffer.toString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void deleteFile(String ref) {
        Path target = staging.dir().resolve(ref).normalize();
        try {
            long size = Files.exists(target) ? Files.size(target) : 0;
            if (Files.deleteIfExists(target)) {
                staging.track(-size);
            }
        } catch (IOException e) {
            log.warn("산출물 파일을 지우지 못했다: {}", ref);
        }
    }

    /** 남은 파일·디렉터리를 깊이 우선으로 지운다 — 경로 목록을 모아 정렬하지 않는다(상수 메모리). */
    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<>() {
            @Override
            public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs)
                    throws IOException {
                Files.deleteIfExists(file);
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult postVisitDirectory(Path dir, IOException exception) throws IOException {
                if (exception != null) {
                    throw exception;
                }
                Files.deleteIfExists(dir);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }

    /** createdAt은 이 산출물을 만든 시각이다 — IR의 source.capturedAt이 그대로 받는다. */
    public record StoredPayload(String body, String checksum, java.time.Instant createdAt) {
    }
}
