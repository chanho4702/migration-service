package com.platform.migrationservice.migration.staging;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 스테이징 볼륨(감사 S-32~S-34, 10_planner_spec §A-4). 페이로드 저장소({@code payloads/})와 W2의 청크
 * 스풀이 같은 볼륨을 쓴다.
 *
 * <ul>
 *   <li>상한 {@code MIGRATION_STAGING_MAX_BYTES}(기본 50GB) — 엔진이 쓰는 바이트(추적값)가 넘으면 바이트 claim을 멈춘다.</li>
 *   <li>디스크 사용률 90%(설정 가능)에서도 멈춘다 — 다른 무엇이 볼륨을 채우는 경우까지 막는다.</li>
 * </ul>
 * 사용량은 디렉터리를 훑지 않는다(수백만 파일). 쓰는 쪽이 {@link #track}으로 더하고 빼고, 정비 루프가
 * DB의 size_bytes 합으로 주기적으로 다시 맞춘다.
 */
@Component
public class StagingVolume {

    private final Path dir;
    private final long maxBytes;
    private final double highWatermark;
    private final AtomicLong trackedBytes = new AtomicLong();

    public StagingVolume(@Value("${platform.migration.staging-dir:./data/migration-staging}") String dir,
                         @Value("${platform.migration.staging-max-bytes:53687091200}") long maxBytes,
                         @Value("${platform.migration.staging-disk-high-watermark:0.9}") double highWatermark) {
        this.dir = Path.of(dir).toAbsolutePath().normalize();
        this.maxBytes = maxBytes;
        this.highWatermark = highWatermark;
    }

    public Path dir() {
        return dir;
    }

    public Path ensureDir(Path relative) {
        Path target = dir.resolve(relative).normalize();
        if (!target.startsWith(dir)) {
            throw new IllegalArgumentException("staging path escapes the volume");
        }
        try {
            Files.createDirectories(target);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return target;
    }

    public long maxBytes() {
        return maxBytes;
    }

    public long trackedBytes() {
        return trackedBytes.get();
    }

    public void track(long delta) {
        trackedBytes.addAndGet(delta);
    }

    public void resetTracked(long value) {
        trackedBytes.set(Math.max(0, value));
    }

    public Usage usage() {
        try {
            Files.createDirectories(dir);
            FileStore store = Files.getFileStore(dir);
            return new Usage(trackedBytes.get(), maxBytes, store.getUsableSpace(), store.getTotalSpace());
        } catch (IOException e) {
            return new Usage(trackedBytes.get(), maxBytes, 0, 0);
        }
    }

    /** 바이트 단계(BYTES 풀)를 계속 집어도 되는가 — 상한·디스크 사용률 둘 다 본다. */
    public boolean acceptsBytes() {
        Usage usage = usage();
        return usage.usedBytes() < maxBytes && usage.diskUsageRatio() < highWatermark;
    }

    /** 쓰기 가능한가(프리플라이트). */
    public boolean writable() {
        try {
            Files.createDirectories(dir);
            Path probe = Files.createTempFile(dir, ".probe", ".tmp");
            Files.deleteIfExists(probe);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public record Usage(long usedBytes, long limitBytes, long freeBytes, long totalBytes) {
        public double diskUsageRatio() {
            return totalBytes <= 0 ? 0 : 1.0 - (double) freeBytes / totalBytes;
        }
    }
}
