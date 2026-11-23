package com.platform.migrationservice.migration.confluence.archive.source;

import com.platform.migrationservice.migration.confluence.archive.ArchiveCodes;
import com.platform.migrationservice.migration.confluence.archive.ArchiveException;
import com.platform.migrationservice.migration.confluence.archive.ArchiveLimits;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

/**
 * 잡 입력의 소스 위치 → {@link ArchiveSource}.
 *
 * - 마운트: `MIGRATION_SOURCE_DIR`(읽기 전용) 아래 상대 경로. 절대 경로·`..`·심볼릭 링크로 루트 밖에 닿으면
 *   {@link ArchiveCodes#SOURCE_OUTSIDE_ROOT}. 디렉터리면 풀린 내보내기, `.zip` 파일이면 zip.
 * - `s3://bucket/key`: {@link RangeReaderFactory}가 있을 때만(아직 구현체 없음 → {@link ArchiveCodes#SOURCE_UNSUPPORTED}).
 *
 * 2TB를 브라우저 업로드로 받지 않는다(기획 §C-4) — 업로드 경로는 여기 없다.
 */
public final class ArchiveSourceResolver {

    /** S3 Range 읽기 공장. 버킷·키·자격증명 해석은 구현체 몫이다. */
    @FunctionalInterface
    public interface RangeReaderFactory {
        RangeReader open(String s3Uri) throws IOException;
    }

    private static final int S3_BLOCK = 8 * 1024 * 1024;
    private static final int S3_BLOCKS = 8;

    private final Path mountRoot;
    private final ArchiveLimits limits;
    private final RangeReaderFactory s3;

    public ArchiveSourceResolver(Path mountRoot, ArchiveLimits limits, RangeReaderFactory s3) {
        this.mountRoot = mountRoot.toAbsolutePath().normalize();
        this.limits = limits;
        this.s3 = s3;
    }

    /**
     * @param location 잡이 지정한 소스(상대 경로 또는 s3 URI)
     * @param workDir  이 잡·이 아카이브 전용 작업 디렉터리(zip 색인 등)
     */
    public ArchiveSource resolve(String location, Path workDir) {
        if (location == null || location.isBlank()) {
            throw new ArchiveException(ArchiveCodes.SOURCE_NOT_FOUND, "empty location");
        }
        if (location.toLowerCase(Locale.ROOT).startsWith("s3://")) {
            return resolveS3(location, workDir);
        }
        Path path = mountPath(location);
        if (Files.isDirectory(path)) {
            return new DirectoryArchiveSource(path, location, limits);
        }
        if (Files.isRegularFile(path) && location.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            FileChannel channel;
            try {
                channel = FileChannel.open(path, StandardOpenOption.READ);
            } catch (IOException e) {
                throw ArchiveException.io(location, e);
            }
            try {
                return new ZipArchiveSource(channel, location, workDir, limits);
            } catch (RuntimeException e) {
                // 손상된 zip이면 생성자가 던진다 — 연 채널을 닫지 않으면 잡마다 파일 핸들·잠금이 샌다(리뷰 63 P2).
                closeQuietly(channel);
                throw e;
            }
        }
        throw new ArchiveException(ArchiveCodes.SOURCE_UNSUPPORTED, location);
    }

    /** 마운트 루트 안의 실제 경로. 밖이면 예외 — 존재 여부를 알려 주기 전에 막는다. */
    Path mountPath(String location) {
        if (location.indexOf('\0') >= 0 || location.indexOf('\\') >= 0) {
            throw new ArchiveException(ArchiveCodes.SOURCE_OUTSIDE_ROOT, "invalid characters");
        }
        Path relative = Path.of(location);
        if (relative.isAbsolute() || relative.getRoot() != null) {
            throw new ArchiveException(ArchiveCodes.SOURCE_OUTSIDE_ROOT, "absolute path");
        }
        Path candidate = mountRoot.resolve(relative).normalize();
        if (!candidate.startsWith(mountRoot)) {
            throw new ArchiveException(ArchiveCodes.SOURCE_OUTSIDE_ROOT, "escapes mount root");
        }
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            throw new ArchiveException(ArchiveCodes.SOURCE_NOT_FOUND, location);
        }
        try {
            Path real = candidate.toRealPath();
            if (!real.startsWith(mountRoot.toRealPath())) {
                throw new ArchiveException(ArchiveCodes.SOURCE_OUTSIDE_ROOT, "symlink escapes mount root");
            }
            return real;
        } catch (IOException e) {
            throw ArchiveException.io(location, e);
        }
    }

    private ArchiveSource resolveS3(String location, Path workDir) {
        if (s3 == null) {
            throw new ArchiveException(ArchiveCodes.SOURCE_UNSUPPORTED, "s3 source not configured");
        }
        if (!location.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            throw new ArchiveException(ArchiveCodes.SOURCE_UNSUPPORTED, "s3 source must be a zip object");
        }
        RangeReader reader;
        try {
            reader = s3.open(location);
        } catch (IOException e) {
            throw ArchiveException.io("s3 source", e);
        }
        RangeSeekableByteChannel channel = null;
        try {
            channel = new RangeSeekableByteChannel(reader, S3_BLOCK, S3_BLOCKS);
            return new ZipArchiveSource(channel, reader.label(), workDir, limits);
        } catch (IOException | RuntimeException e) {
            // 채널을 닫으면 리더(소유한 S3 클라이언트)도 닫힌다. 채널을 못 만들었으면 리더를 직접 닫는다.
            if (channel != null) {
                closeQuietly(channel);
            } else {
                closeQuietly(reader);
            }
            if (e instanceof IOException io) {
                throw ArchiveException.io("s3 source", io);
            }
            throw (RuntimeException) e;
        }
    }

    private static void closeQuietly(AutoCloseable resource) {
        try {
            resource.close();
        } catch (Exception ignored) {
            // 실패 경로의 정리 — 원래 예외를 가리지 않는다
        }
    }
}
