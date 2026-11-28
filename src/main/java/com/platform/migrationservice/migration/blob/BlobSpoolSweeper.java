package com.platform.migrationservice.migration.blob;

import com.platform.migrationservice.migration.staging.StagingVolume;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 첨부 스풀 청소(Codex 64 #6). 스풀({@code blobs/{job}/{blobId}.bin})은 확정 뒤 지우지만, 확정 커밋과 삭제 사이에
 * 죽거나 실패로 끝난 첨부의 스풀은 남는다. 정비 루프(기동 직후 포함)가 이것을 지운다.
 *
 * <ul>
 *   <li>잡 디렉터리: 잡이 없거나 끝났으면(RUNNING·PAUSED·PENDING이 아니면) 통째로 지운다 — 재시도·델타는 원본에서 다시 연다.</li>
 *   <li>{@code .bin}: blob이 없거나 COMPLETED·DEAD_LETTER·SKIPPED면 지운다.</li>
 *   <li>{@code .part}: {@link #PART_IDLE} 동안 바뀌지 않았으면(쓰는 중이 아니면) 지운다 — 죽은 쓰기의 잔해.</li>
 * </ul>
 * 디렉터리를 훑는 것은 {@code blobs/}뿐이다(진행 중·잔여 스풀만 있어 작다). 남은 스풀 바이트를 돌려줘 스테이징
 * 추적값을 페이로드 합 + 스풀 합으로 다시 맞추게 한다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class BlobSpoolSweeper {

    static final Duration PART_IDLE = Duration.ofMinutes(10);
    private static final Set<String> ACTIVE_JOB = Set.of("PENDING", "RUNNING", "PAUSED");
    private static final Set<String> CLOSED_BLOB = Set.of("COMPLETED", "DEAD_LETTER", "SKIPPED");

    private final StagingVolume staging;
    private final JdbcTemplate jdbc;

    public record Result(long remainingBytes, int deletedFiles, long deletedBytes) {
    }

    public Result sweep(Instant now) {
        Path root = staging.dir().resolve("blobs");
        if (!Files.isDirectory(root)) {
            return new Result(0, 0, 0);
        }
        long remaining = 0;
        int deleted = 0;
        long freed = 0;
        try (DirectoryStream<Path> jobsDirs = Files.newDirectoryStream(root)) {
            for (Path jobDir : jobsDirs) {
                Long jobId = parse(jobDir.getFileName().toString());
                if (jobId == null || !Files.isDirectory(jobDir)) {
                    continue;
                }
                List<String> status = jdbc.queryForList("SELECT status FROM migration_job WHERE id = ?", String.class,
                        jobId);
                boolean active = !status.isEmpty() && ACTIVE_JOB.contains(status.get(0));
                Map<Long, Path> spools = new HashMap<>();
                try (DirectoryStream<Path> files = Files.newDirectoryStream(jobDir)) {
                    for (Path file : files) {
                        String name = file.getFileName().toString();
                        long size = Files.size(file);
                        if (!active) {
                            freed += delete(file, size);
                            deleted++;
                        } else if (name.endsWith(".part")) {
                            FileTime modified = Files.getLastModifiedTime(file);
                            if (modified.toInstant().isBefore(now.minus(PART_IDLE))) {
                                freed += delete(file, size);
                                deleted++;
                            } else {
                                remaining += size;
                            }
                        } else if (name.endsWith(".bin") && parse(name.substring(0, name.length() - 4)) != null) {
                            spools.put(parse(name.substring(0, name.length() - 4)), file);
                        } else {
                            remaining += size;
                        }
                    }
                }
                if (!active) {
                    deleteQuietly(jobDir);
                    continue;
                }
                Set<Long> closed = closedOrMissing(jobId, spools.keySet());
                for (Map.Entry<Long, Path> spool : spools.entrySet()) {
                    long size = Files.size(spool.getValue());
                    if (closed.contains(spool.getKey())) {
                        freed += delete(spool.getValue(), size);
                        deleted++;
                    } else {
                        remaining += size;
                    }
                }
            }
        } catch (IOException e) {
            log.warn("첨부 스풀 청소 중 디렉터리를 읽지 못했다", e);
        }
        if (deleted > 0) {
            log.info("첨부 스풀 청소: 파일 {}개, {}바이트를 지웠다", deleted, freed);
        }
        return new Result(remaining, deleted, freed);
    }

    private Set<Long> closedOrMissing(long jobId, Set<Long> blobIds) {
        if (blobIds.isEmpty()) {
            return Set.of();
        }
        Set<Long> open = new HashSet<>();
        Set<Long> closed = new HashSet<>(blobIds);
        jdbc.query(con -> {
            var ps = con.prepareStatement("SELECT id, status FROM migration_blob WHERE job_id = ? AND id = ANY(?)");
            ps.setLong(1, jobId);
            ps.setArray(2, con.createArrayOf("bigint", blobIds.toArray()));
            return ps;
        }, rs -> {
            if (!CLOSED_BLOB.contains(rs.getString(2))) {
                open.add(rs.getLong(1));
            }
        });
        closed.removeAll(open);
        return closed;
    }

    private static long delete(Path file, long size) {
        try {
            return Files.deleteIfExists(file) ? size : 0;
        } catch (IOException e) {
            return 0;
        }
    }

    private static void deleteQuietly(Path dir) {
        try {
            Files.deleteIfExists(dir);
        } catch (IOException ignored) {
            // 다른 노드가 막 새 파일을 만들었다 — 다음 청소에서 다시 본다
        }
    }

    private static Long parse(String value) {
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
