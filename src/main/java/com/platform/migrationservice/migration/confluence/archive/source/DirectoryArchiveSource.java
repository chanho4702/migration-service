package com.platform.migrationservice.migration.confluence.archive.source;

import com.platform.migrationservice.migration.confluence.archive.ArchiveCodes;
import com.platform.migrationservice.migration.confluence.archive.ArchiveException;
import com.platform.migrationservice.migration.confluence.archive.ArchiveIssue;
import com.platform.migrationservice.migration.confluence.archive.ArchiveLimits;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 디렉터리로 풀린 내보내기(운영자가 이미 풀어 둔 백업). 모든 접근은 루트 안으로 제한한다:
 * 이름 안전 검사 → 정규화 경로의 접두사 검사 → 실제 경로(심볼릭 링크 해석 후)의 접두사 검사.
 * 마지막 단계가 있어야 아카이브 안의 심볼릭 링크가 `/etc`를 가리키는 경우를 막는다.
 */
public final class DirectoryArchiveSource implements ArchiveSource {

    private final Path root;
    private final Path realRoot;
    private final String label;
    private final ArchiveLimits limits;

    public DirectoryArchiveSource(Path root, String label, ArchiveLimits limits) {
        try {
            this.root = root.toAbsolutePath().normalize();
            this.realRoot = this.root.toRealPath();
        } catch (IOException e) {
            throw new ArchiveException(ArchiveCodes.SOURCE_NOT_FOUND, label);
        }
        this.label = label;
        this.limits = limits;
    }

    @Override
    public String label() {
        return label;
    }

    @Override
    public Optional<ArchiveEntry> find(String name) {
        Optional<Path> path = resolve(name);
        if (path.isEmpty()) {
            return Optional.empty();
        }
        try {
            BasicFileAttributes attrs = Files.readAttributes(path.get(), BasicFileAttributes.class);
            if (!attrs.isRegularFile()) {
                return Optional.empty();
            }
            return Optional.of(new ArchiveEntry(name, attrs.size(), attrs.size(), -1, -1));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /** 루트 안의 실제 파일 경로. 밖이면 빈 값. */
    private Optional<Path> resolve(String name) {
        if (!ArchiveEntryNames.isSafe(name)) {
            return Optional.empty();
        }
        Path candidate = root.resolve(name).normalize();
        if (!candidate.startsWith(root) || !Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            Path real = candidate.toRealPath();
            return real.startsWith(realRoot) ? Optional.of(real) : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    @Override
    public InputStream open(ArchiveEntry entry) {
        Path path = resolve(entry.name())
                .orElseThrow(() -> new ArchiveException(ArchiveCodes.SOURCE_NOT_FOUND, entry.name()));
        try {
            long size = Files.size(path);
            if (size > limits.maxEntryBytes()) {
                throw new ArchiveException(ArchiveCodes.ENTRY_TOO_LARGE, entry.name());
            }
            // 선언 크기 = 실제 크기라 폭탄은 없지만, 읽는 동안 파일이 자라는 경우를 같은 가드로 막는다.
            return new ZipArchiveSource.GuardedInputStream(Files.newInputStream(path), entry.name(),
                    size, -1, limits.maxEntryBytes());
        } catch (IOException e) {
            throw ArchiveException.io(entry.name(), e);
        }
    }

    @Override
    public List<String> rootCandidates(String fileName) {
        List<String> out = new ArrayList<>();
        if (find(fileName).isPresent()) {
            out.add(fileName);
        }
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(root)) {
            int seen = 0;
            for (Path dir : dirs) {
                if (++seen > 1024) {
                    break; // 루트에 디렉터리가 수천 개면 내보내기 루트가 아니다
                }
                if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                    String name = dir.getFileName() + "/" + fileName;
                    if (find(name).isPresent()) {
                        out.add(name);
                    }
                }
            }
        } catch (IOException e) {
            throw ArchiveException.io(label, e);
        }
        return out;
    }

    @Override
    public List<ArchiveIssue> scanIssues() {
        return List.of();
    }

    @Override
    public long scanIssueCount() {
        return 0;
    }

    @Override
    public void close() {
        // 연 핸들이 없다
    }
}
