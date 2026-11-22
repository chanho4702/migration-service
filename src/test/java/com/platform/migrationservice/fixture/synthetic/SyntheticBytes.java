package com.platform.migrationservice.fixture.synthetic;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 시드 결정적 바이트 스트림(W0). 같은 (seed, size)는 언제나 같은 바이트다 — 대용량 테스트가 파일을 리포에
 * 커밋하지 않고 테스트 안에서 합성한다. 64KB 블록마다 독립 시드라 임의 오프셋부터 읽을 수 있다(재개 테스트).
 *
 * <p>힙을 쓰지 않는다(블록 버퍼 하나). 5GB 스트림도 그대로 흘릴 수 있다.
 */
public final class SyntheticBytes extends InputStream {

    static final int BLOCK = 64 * 1024;

    private final long seed;
    private final long size;
    private long position;
    private final byte[] block = new byte[BLOCK];
    private long blockIndex = -1;

    public SyntheticBytes(long seed, long size) {
        this(seed, size, 0);
    }

    public SyntheticBytes(long seed, long size, long offset) {
        if (size < 0 || offset < 0 || offset > size) {
            throw new IllegalArgumentException("bad size/offset");
        }
        this.seed = seed;
        this.size = size;
        this.position = offset;
    }

    public long size() {
        return size;
    }

    @Override
    public int read() {
        if (position >= size) {
            return -1;
        }
        fill(position / BLOCK);
        return block[(int) (position++ % BLOCK)] & 0xff;
    }

    @Override
    public int read(byte[] buffer, int off, int len) {
        if (position >= size) {
            return -1;
        }
        int total = 0;
        while (len > 0 && position < size) {
            fill(position / BLOCK);
            int inBlock = (int) (position % BLOCK);
            int n = (int) Math.min(Math.min(len, BLOCK - inBlock), size - position);
            System.arraycopy(block, inBlock, buffer, off, n);
            position += n;
            off += n;
            len -= n;
            total += n;
        }
        return total;
    }

    @Override
    public long skip(long n) {
        long skipped = Math.min(n, size - position);
        position += skipped;
        return skipped;
    }

    @Override
    public int available() {
        return (int) Math.min(Integer.MAX_VALUE, size - position);
    }

    private void fill(long index) {
        if (index == blockIndex) {
            return;
        }
        // xorshift64* — 빠르고 결정적이다. 블록마다 시드를 섞어 임의 접근이 된다.
        long x = seed ^ (index * 0x9E3779B97F4A7C15L) ^ 0xD1B54A32D192ED03L;
        if (x == 0) {
            x = 1;
        }
        for (int i = 0; i < BLOCK; i += 8) {
            x ^= x >>> 12;
            x ^= x << 25;
            x ^= x >>> 27;
            long v = x * 0x2545F4914F6CDD1DL;
            for (int b = 0; b < 8; b++) {
                block[i + b] = (byte) (v >>> (b * 8));
            }
        }
        blockIndex = index;
    }

    /** 전체 SHA-256(스트리밍 계산, 메모리 일정). */
    public static String sha256(long seed, long size) {
        try (InputStream in = new SyntheticBytes(seed, size)) {
            return sha256(in);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sha256(InputStream in) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[BLOCK];
            int n;
            while ((n = in.read(buffer)) > 0) {
                digest.update(buffer, 0, n);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return sha256(in);
        }
    }

    public void writeTo(OutputStream out) throws IOException {
        byte[] buffer = new byte[BLOCK];
        int n;
        while ((n = read(buffer)) > 0) {
            out.write(buffer, 0, n);
        }
    }
}
