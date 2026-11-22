package com.platform.migrationservice.migration.source;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * 아카이브 원본의 마운트 루트({@code MIGRATION_SOURCE_DIR}, 기본 {@code /data/migration-source}, 읽기 전용).
 *
 * <p>사용자 입력 경로는 이 루트 아래 상대경로로만 받는다. {@code ..}·절대경로·심볼릭 링크로 루트 밖을
 * 가리키면 거부한다(경로 탐색 — SSRF 규칙의 파일판). 실제 경로(toRealPath)로 다시 확인해 링크 탈출도 막는다.
 */
@Component
public class MigrationSourcePaths {

    private static final char BACKSLASH = (char) 92;

    public static final String OUTSIDE_ROOT = "허용된 원본 디렉터리 밖은 읽을 수 없습니다";

    private final Path root;

    public MigrationSourcePaths(@Value("${platform.migration.source-dir:/data/migration-source}") String root) {
        this.root = Path.of(root).toAbsolutePath().normalize();
    }

    public Path root() {
        return root;
    }

    public boolean rootExists() {
        return Files.isDirectory(root);
    }

    /**
     * 상대경로를 루트 아래 실제 경로로 푼다. 없는 파일이면 {@link IllegalArgumentException}.
     */
    public Path resolve(String relative) {
        String value = relative == null ? "" : relative.trim().replace(BACKSLASH, '/');
        while (value.startsWith("/")) {
            value = value.substring(1);
        }
        Path candidate;
        try {
            candidate = root.resolve(value).normalize();
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("원본 경로 형식이 올바르지 않습니다");
        }
        if (!candidate.startsWith(root)) {
            throw new IllegalArgumentException(OUTSIDE_ROOT);
        }
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS) && !Files.exists(candidate)) {
            throw new IllegalArgumentException("원본 경로를 찾을 수 없습니다: " + value);
        }
        try {
            Path real = candidate.toRealPath();
            Path realRoot = root.toRealPath();
            if (!real.startsWith(realRoot)) {
                throw new IllegalArgumentException(OUTSIDE_ROOT);
            }
            return real;
        } catch (IOException e) {
            throw new IllegalArgumentException("원본 경로를 읽을 수 없습니다: " + value);
        }
    }

    /** 루트 기준 상대경로(응답용, 항상 '/' 구분). */
    public String relativize(Path path) {
        try {
            return root.toRealPath().relativize(path).toString().replace(BACKSLASH, '/');
        } catch (IOException e) {
            return root.relativize(path).toString().replace(BACKSLASH, '/');
        }
    }
}
