package com.platform.migrationservice.migration.confluence.archive.source;

import com.platform.migrationservice.migration.confluence.archive.ArchiveIssue;

import java.io.Closeable;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;

/**
 * 읽기 전용 아카이브 하나 — 풀린 디렉터리든 zip이든(마운트 파일·S3 Range) 같은 모양으로 보인다.
 *
 * 규칙:
 * - 이름은 {@link ArchiveEntryNames#isSafe(String)}를 통과한 상대 경로만 받는다. 밖으로 나가는 이름은
 *   찾지 못한 것과 같다(예외가 아니라 빈 값) — 경로 탐색 시도를 존재 여부 탐지에 쓰지 못하게.
 * - 바이트는 스트림으로만 내준다. 엔트리를 통째로 메모리에 올리는 API는 두지 않는다.
 * - 구현체는 여러 스레드가 함께 써도 된다.
 */
public interface ArchiveSource extends Closeable {

    /** 로그·이슈용 표시 이름. 자격증명이나 서명 URL을 담지 않는다. */
    String label();

    Optional<ArchiveEntry> find(String name);

    /**
     * 엔트리 바이트 스트림. 읽는 동안 선언 크기 초과(폭탄)·CRC 불일치를 검사하고, 어기면
     * {@link com.platform.migrationservice.migration.confluence.archive.ArchiveException}을 던진다.
     */
    InputStream open(ArchiveEntry entry);

    /**
     * 루트 또는 한 단계 아래 폴더에서 이 파일 이름을 가진 엔트리 경로들(내보내기 루트 찾기용).
     * 백업을 다시 압축하면서 폴더 하나로 감싸는 경우가 흔해서 한 단계까지 본다.
     */
    List<String> rootCandidates(String fileName);

    /** 열 때(스캔 때) 거부한 엔트리 등. 상한까지만 기억한다. */
    List<ArchiveIssue> scanIssues();

    /** 스캔 이슈 총수(기억하지 못한 것까지). */
    long scanIssueCount();

    @Override
    void close();
}
