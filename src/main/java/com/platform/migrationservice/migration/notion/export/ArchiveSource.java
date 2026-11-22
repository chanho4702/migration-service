package com.platform.migrationservice.migration.notion.export;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * 아카이브 파트 하나의 바이트를 <b>위치 지정</b>으로 읽는 출처.
 *
 * <p>왜 {@code SeekableByteChannel}이 아닌가: 채널의 position은 공유 상태라 여러 워커가 같은 파트의
 * 다른 엔트리를 동시에 읽으면 서로의 위치를 밟는다. 위치 지정 읽기({@code FileChannel.read(dst, pos)})는
 * 상태가 없어 동시에 써도 안전하다. S3는 Range GET이 같은 모양이라 어댑터 하나로 붙는다(W4의
 * S3 소스가 이 인터페이스를 구현하면 된다).</p>
 */
public interface ArchiveSource extends Closeable {

    /** 파트 전체 바이트 수. */
    long size() throws IOException;

    /**
     * {@code position}부터 {@code dst}의 남은 자리만큼 읽는다. 끝이면 -1.
     * 짧게 읽을 수 있다 — 호출자가 반복한다.
     */
    int read(ByteBuffer dst, long position) throws IOException;

    /** 읽기 전용 로컬 파일. 마운트 경로(`MIGRATION_SOURCE_DIR`) 검사는 호출자 몫이다. */
    static ArchiveSource ofFile(Path path) throws IOException {
        FileChannel channel = FileChannel.open(path, StandardOpenOption.READ);
        return new ArchiveSource() {
            @Override
            public long size() throws IOException {
                return channel.size();
            }

            @Override
            public int read(ByteBuffer dst, long position) throws IOException {
                return channel.read(dst, position);
            }

            @Override
            public void close() throws IOException {
                channel.close();
            }
        };
    }
}
