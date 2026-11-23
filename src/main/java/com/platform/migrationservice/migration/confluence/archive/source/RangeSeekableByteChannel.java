package com.platform.migrationservice.migration.confluence.archive.source;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@link RangeReader} 위의 읽기 전용 {@link SeekableByteChannel}. 고정 크기 블록 LRU 캐시를 둔다
 * (기본 8MB × 8 = 힙 64MB 상한 — 기획 §C-4). zip 중앙 디렉터리 스캔과 entities.xml 순차 읽기는
 * 블록 단위 Range GET으로, 첨부 엔트리 랜덤 접근은 필요한 블록만 받는다.
 *
 * 스레드 안전: 위치를 가진 채널이라 모든 연산을 this로 직렬화한다. 엔트리를 병렬로 많이 읽을 노드는
 * 스트림마다 채널을 따로 여는 편이 낫다(캐시는 채널마다 따로다).
 */
public final class RangeSeekableByteChannel implements SeekableByteChannel {

    private final RangeReader reader;
    private final int blockSize;
    private final long size;
    private final Map<Long, byte[]> cache;
    private long position;
    private boolean open = true;

    public RangeSeekableByteChannel(RangeReader reader, int blockSize, int maxBlocks) throws IOException {
        if (blockSize <= 0 || maxBlocks <= 0) {
            throw new IllegalArgumentException("blockSize/maxBlocks");
        }
        this.reader = reader;
        this.blockSize = blockSize;
        this.size = reader.length();
        this.cache = new LinkedHashMap<>(maxBlocks * 2, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, byte[]> eldest) {
                return size() > maxBlocks;
            }
        };
    }

    @Override
    public synchronized int read(ByteBuffer dst) throws IOException {
        ensureOpen();
        if (position >= size) {
            return -1;
        }
        int total = 0;
        while (dst.hasRemaining() && position < size) {
            long blockIndex = position / blockSize;
            byte[] block = block(blockIndex);
            int inBlock = (int) (position - blockIndex * blockSize);
            int available = (int) Math.min(block.length - inBlock, size - position);
            int n = Math.min(available, dst.remaining());
            dst.put(block, inBlock, n);
            position += n;
            total += n;
        }
        return total;
    }

    private byte[] block(long index) throws IOException {
        byte[] cached = cache.get(index);
        if (cached != null) {
            return cached;
        }
        long start = index * blockSize;
        int len = (int) Math.min(blockSize, size - start);
        byte[] data = new byte[len];
        reader.readFully(start, data, 0, len);
        cache.put(index, data);
        return data;
    }

    /** 원본 객체 버전 지문(S3 ETag). 모르면 null. */
    public String versionTag() {
        return reader.versionTag();
    }

    @Override
    public int write(ByteBuffer src) {
        throw new NonWritableChannelException();
    }

    @Override
    public synchronized long position() throws IOException {
        ensureOpen();
        return position;
    }

    @Override
    public synchronized SeekableByteChannel position(long newPosition) throws IOException {
        ensureOpen();
        if (newPosition < 0) {
            throw new IllegalArgumentException("negative position");
        }
        position = newPosition;
        return this;
    }

    @Override
    public long size() throws IOException {
        ensureOpen();
        return size;
    }

    @Override
    public SeekableByteChannel truncate(long newSize) {
        throw new NonWritableChannelException();
    }

    @Override
    public synchronized boolean isOpen() {
        return open;
    }

    @Override
    public synchronized void close() throws IOException {
        if (open) {
            open = false;
            cache.clear();
            reader.close();
        }
    }

    private void ensureOpen() throws ClosedChannelException {
        if (!open) {
            throw new ClosedChannelException();
        }
    }
}
