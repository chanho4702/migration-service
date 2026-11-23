package com.platform.migrationservice.migration.notion.export;

import java.io.IOException;
import java.io.InputStream;
import java.util.function.Consumer;

/**
 * 노션 내보내기 파서가 아카이브에 기대는 면 — 엔트리 훑기와 좌표로 열기.
 *
 * <p>이 인터페이스로 끊어 둔 이유: zip 리더를 BE3의 {@code confluence.archive.source.ZipArchiveSource}
 * (디렉터리 소스·S3 Range·디스크 정렬 색인)와 하나로 합칠 예정이다. 합칠 때는 그쪽 리더를 감싸는 어댑터가
 * 이 인터페이스를 구현하면 되고, 스캐너·정규화·엔진 handler는 바뀌지 않는다. 지금 구현은
 * {@link NotionExportArchive}(자체 스트리밍 중앙 디렉터리 리더) 하나다.</p>
 */
public interface NotionArchive extends AutoCloseable {

    NotionExportLimits limits();

    int partCount();

    /** 전 파트의 엔트리를 순번 순서로 훑는다(상태 없음 — 몇 번이고 다시 불러도 같은 순서). */
    void forEachEntry(Consumer<ZipPartReader.CentralEntry> consumer) throws IOException;

    /** 좌표의 엔트리 이름(정규화 전 원문). */
    String entryName(ZipEntryLocator locator) throws IOException;

    /** 좌표로 엔트리 바이트를 연다(크기·CRC 검증 스트림). */
    InputStream open(ZipEntryLocator locator) throws IOException;

    /** 매니페스트 sha256 대조(값이 있는 파트만). 어긋나면 {@code PART_MISMATCH}. 구현이 할 수 없으면 아무것도 안 한다. */
    default void verifyChecksums() throws IOException {
    }

    /** 같은 대조. 큰 파트를 읽는 동안 {@code progress}를 수시로 부른다(색인 lease 연장 — 50GB 파트는 몇 분 걸린다). */
    default void verifyChecksums(Runnable progress) throws IOException {
        verifyChecksums();
    }

    @Override
    void close() throws IOException;
}
