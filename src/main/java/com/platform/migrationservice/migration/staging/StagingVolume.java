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
    /** 쓰기 전에 잡아 둔 자리(이 노드에서 진행 중인 스풀). 끝나면 실측값으로 바꿔 track한다(64 #6). */
    private final AtomicLong reservedBytes = new AtomicLong();

    /** 제어 산출물(manifest·IR·스냅샷 등) 몫으로 첨부 예약이 쓰지 못하게 남겨 두는 자리(Codex 77). */
    private final long controlHeadroom;

    /** 호환·테스트용 — 제어 몫은 기본 비율(5%, 최소 256MiB, 상한의 절반 이하). */
    public StagingVolume(String dir, long maxBytes, double highWatermark) {
        this(dir, maxBytes, highWatermark, DEFAULT_HEADROOM_RATIO, DEFAULT_HEADROOM_MIN);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public StagingVolume(@Value("${platform.migration.staging-dir:./data/migration-staging}") String dir,
                         @Value("${platform.migration.staging-max-bytes:53687091200}") long maxBytes,
                         @Value("${platform.migration.staging-disk-high-watermark:0.9}") double highWatermark,
                         @Value("${platform.migration.staging-control-headroom-ratio:0.05}") double headroomRatio,
                         @Value("${platform.migration.staging-control-headroom-min-bytes:268435456}") long headroomMin) {
        this.dir = Path.of(dir).toAbsolutePath().normalize();
        this.maxBytes = maxBytes;
        this.highWatermark = highWatermark;
        // 상한의 비율과 최소값 중 큰 값, 다만 상한의 절반을 넘지 않게(작은 볼륨에서 첨부 몫이 0이 되지 않게).
        long wanted = Math.max((long) (maxBytes * Math.max(0, headroomRatio)), Math.max(0, headroomMin));
        this.controlHeadroom = Math.min(wanted, maxBytes / 2);
    }

    static final double DEFAULT_HEADROOM_RATIO = 0.05;
    static final long DEFAULT_HEADROOM_MIN = 256L * 1024 * 1024;

    public long controlHeadroom() {
        return controlHeadroom;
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

    public long reservedBytes() {
        return reservedBytes.get();
    }

    /**
     * 쓰기 전에 자리를 잡는다(Codex 64 #6). 추적값 + 예약 + 이번 몫이 상한을 넘거나, 이번 몫을 빼면 디스크 사용률이
     * 상한 수위를 넘으면 거절한다 — 다 쓴 뒤에 세면 동시 스풀 여러 개가 상한을 몇 배로 넘는다.
     */
    public boolean tryReserve(long bytes) {
        return reserve(bytes, maxBytes - controlHeadroom, true);
    }

    /**
     * 제어 산출물(manifest·IR·스냅샷·마크다운) 예약 — 첨부가 쓰지 못하는 머리 몫(controlHeadroom)까지 쓸 수 있다(Codex 77).
     * 첨부가 상한까지 채워도 그 첨부를 앞으로 보내는 작은 산출물 쓰기는 통과해 항목이 끝나고 자리가 빈다. 디스크 수위
     * 대신 물리 여유만 본다(머리 몫은 작다). 머리 몫까지 넘으면 기존 역압(THROTTLED)이 그대로다.
     */
    public boolean tryReserveControl(long bytes) {
        return reserve(bytes, maxBytes, false);
    }

    private boolean reserve(long bytes, long limit, boolean watermark) {
        if (bytes <= 0) {
            return true;
        }
        long free;
        long total;
        try {
            Files.createDirectories(dir);
            FileStore store = Files.getFileStore(dir);
            free = store.getUsableSpace();
            total = store.getTotalSpace();
        } catch (IOException e) {
            return false;
        }
        while (true) {
            long reserved = reservedBytes.get();
            if (trackedBytes.get() + reserved + bytes > limit) {
                return false;
            }
            if (watermark && total > 0 && 1.0 - (double) (free - reserved - bytes) / total >= highWatermark) {
                return false;
            }
            if (!watermark && free - reserved - bytes < 0) {
                return false;
            }
            if (reservedBytes.compareAndSet(reserved, reserved + bytes)) {
                return true;
            }
        }
    }

    public void release(long bytes) {
        if (bytes > 0) {
            reservedBytes.addAndGet(-bytes);
        }
    }

    public Usage usage() {
        try {
            Files.createDirectories(dir);
            FileStore store = Files.getFileStore(dir);
            return new Usage(trackedBytes.get() + reservedBytes.get(), maxBytes, store.getUsableSpace(),
                    store.getTotalSpace());
        } catch (IOException e) {
            return new Usage(trackedBytes.get() + reservedBytes.get(), maxBytes, 0, 0);
        }
    }

    /** 바이트 단계(BYTES 풀)를 계속 집어도 되는가 — 상한·디스크 사용률 둘 다 본다. */
    public boolean acceptsBytes() {
        Usage usage = usage();
        // 첨부·새 항목 몫은 머리 몫(controlHeadroom)을 뺀 데까지 — 머리 몫은 진행 중 항목의 제어 산출물이 쓴다.
        return usage.usedBytes() < maxBytes - controlHeadroom && usage.diskUsageRatio() < highWatermark;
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
