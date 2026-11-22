package com.platform.migrationservice.fixture.synthetic;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;

/**
 * 스파스 파일(W0). {@link RandomAccessFile#setLength}로 큰 파일을 디스크 사용 없이(파일시스템이 지원하면)
 * 만든다. 내용은 0이다 — 해시가 필요하면 {@link SyntheticBytes#sha256(java.io.InputStream)}로 흘려 계산한다.
 */
public final class SparseFiles {

    private SparseFiles() {
    }

    public static Path create(Path file, long size) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
            raf.setLength(size);
        }
        return file;
    }
}
