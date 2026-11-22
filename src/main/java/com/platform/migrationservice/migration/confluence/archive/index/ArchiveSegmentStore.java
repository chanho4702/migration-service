package com.platform.migrationservice.migration.confluence.archive.index;

import com.platform.migrationservice.migration.confluence.archive.ArchiveException;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * 색인한 객체를 담는 세그먼트 파일(`seg-NNNNN.bin`). 레코드 하나를 독립적으로 압축하므로(512바이트 초과 시
 * Deflate) 위치(세그먼트, 오프셋, 길이)만 알면 그 레코드만 읽어 풀 수 있다 — gzip 스트림 하나로 묶으면
 * 중간 레코드를 읽으려고 앞을 전부 풀어야 한다.
 *
 * 위치는 long 하나로 접는다: 상위 24비트 세그먼트 번호, 하위 40비트 오프셋(세그먼트 최대 1TB, 실제는 256MB에서 넘긴다).
 */
public final class ArchiveSegmentStore {

    static final long SEGMENT_BYTES = 256L * 1024 * 1024;
    private static final int COMPRESS_THRESHOLD = 512;
    private static final int FLAG_DEFLATED = 1;
    private static final int OFFSET_BITS = 40;

    private ArchiveSegmentStore() {
    }

    static Path segmentPath(Path dir, int segment) {
        return dir.resolve(String.format("seg-%05d.bin", segment));
    }

    public static long location(int segment, long offset) {
        return ((long) segment << OFFSET_BITS) | offset;
    }

    /** 순차 쓰기. 한 스레드(색인 단계)만 쓴다. */
    public static final class Writer implements Closeable {
        private final Path dir;
        private final ByteArrayOutputStream scratch = new ByteArrayOutputStream(4096);
        private final Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        private byte[] deflateBuffer = new byte[8192];
        private int segment = -1;
        private OutputStream out;
        private long offset;
        private long totalBytes;

        public Writer(Path dir) {
            this.dir = dir;
        }

        /** 레코드를 쓰고 {@code [location, length]}를 돌려준다. */
        public long[] append(ArchiveObject object) {
            try {
                scratch.reset();
                encode(object, new DataOutputStream(scratch));
                byte[] raw = scratch.toByteArray();
                byte flags = 0;
                byte[] body = raw;
                int bodyLen = raw.length;
                if (raw.length > COMPRESS_THRESHOLD) {
                    deflater.reset();
                    deflater.setInput(raw);
                    deflater.finish();
                    int n = 0;
                    if (deflateBuffer.length < raw.length + 64) {
                        deflateBuffer = new byte[raw.length + 64];
                    }
                    while (!deflater.finished()) {
                        n += deflater.deflate(deflateBuffer, n, deflateBuffer.length - n);
                        if (n == deflateBuffer.length && !deflater.finished()) {
                            deflateBuffer = java.util.Arrays.copyOf(deflateBuffer, deflateBuffer.length * 2);
                        }
                    }
                    if (n < raw.length) {
                        flags = FLAG_DEFLATED;
                        body = deflateBuffer;
                        bodyLen = n;
                    }
                }
                int length = 1 + bodyLen;
                if (out == null || offset + length > SEGMENT_BYTES) {
                    rotate();
                }
                long location = location(segment, offset);
                out.write(flags);
                out.write(body, 0, bodyLen);
                offset += length;
                totalBytes += length;
                return new long[]{location, length};
            } catch (IOException e) {
                throw ArchiveException.io("세그먼트 쓰기", e);
            }
        }

        private void rotate() throws IOException {
            if (out != null) {
                out.close();
            }
            segment++;
            out = new java.io.BufferedOutputStream(Files.newOutputStream(segmentPath(dir, segment)), 256 * 1024);
            offset = 0;
        }

        public int segments() {
            return segment + 1;
        }

        public long totalBytes() {
            return totalBytes;
        }

        @Override
        public void close() {
            deflater.end();
            if (out != null) {
                try {
                    out.close();
                } catch (IOException e) {
                    throw ArchiveException.io("세그먼트 닫기", e);
                }
            }
        }
    }

    /** 위치 지정 읽기. 여러 스레드가 함께 써도 된다. */
    public static final class Reader implements Closeable {
        private final Path dir;
        private final Map<Integer, FileChannel> channels = new LinkedHashMap<>();

        public Reader(Path dir) {
            this.dir = dir;
        }

        public ArchiveObject read(long location, int length) {
            int segment = (int) (location >>> OFFSET_BITS);
            long offset = location & ((1L << OFFSET_BITS) - 1);
            ByteBuffer buffer = ByteBuffer.allocate(length);
            try {
                FileChannel ch = channel(segment);
                long pos = offset;
                while (buffer.hasRemaining()) {
                    int n = ch.read(buffer, pos);
                    if (n < 0) {
                        throw new java.io.EOFException("segment truncated");
                    }
                    pos += n;
                }
                byte[] bytes = buffer.array();
                byte[] raw;
                if ((bytes[0] & FLAG_DEFLATED) != 0) {
                    Inflater inflater = new Inflater();
                    try {
                        inflater.setInput(bytes, 1, length - 1);
                        ByteArrayOutputStream inflated = new ByteArrayOutputStream(length * 4);
                        byte[] chunk = new byte[8192];
                        while (!inflater.finished()) {
                            int n = inflater.inflate(chunk);
                            if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                                throw new IOException("segment record truncated");
                            }
                            inflated.write(chunk, 0, n);
                        }
                        raw = inflated.toByteArray();
                    } finally {
                        inflater.end();
                    }
                } else {
                    raw = java.util.Arrays.copyOfRange(bytes, 1, length);
                }
                return decode(new DataInputStream(new java.io.ByteArrayInputStream(raw)));
            } catch (IOException | DataFormatException e) {
                throw ArchiveException.io("세그먼트 읽기", e);
            }
        }

        private synchronized FileChannel channel(int segment) throws IOException {
            FileChannel ch = channels.get(segment);
            if (ch == null) {
                ch = FileChannel.open(segmentPath(dir, segment), StandardOpenOption.READ);
                channels.put(segment, ch);
            }
            return ch;
        }

        @Override
        public synchronized void close() {
            for (FileChannel ch : channels.values()) {
                try {
                    ch.close();
                } catch (IOException ignored) {
                    // 읽기 전용
                }
            }
            channels.clear();
        }
    }

    private static void encode(ArchiveObject object, DataOutputStream out) throws IOException {
        writeString(out, object.className());
        writeString(out, object.id());
        out.writeInt(object.properties().size());
        for (Map.Entry<String, ArchiveObject.Value> e : object.properties().entrySet()) {
            writeString(out, e.getKey());
            ArchiveObject.Value v = e.getValue();
            if (v.isRef()) {
                out.writeByte(1);
                writeString(out, v.refClass());
                writeString(out, v.refId());
            } else {
                out.writeByte(0);
                writeString(out, v.text());
            }
        }
    }

    private static ArchiveObject decode(DataInputStream in) throws IOException {
        String className = readString(in);
        String id = readString(in);
        int count = in.readInt();
        Map<String, ArchiveObject.Value> props = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            String name = readString(in);
            byte type = in.readByte();
            if (type == 1) {
                props.put(name, ArchiveObject.Value.ref(readString(in), readString(in)));
            } else {
                props.put(name, ArchiveObject.Value.text(readString(in)));
            }
        }
        return new ArchiveObject(className, id, props);
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        if (value == null) {
            out.writeInt(-1);
            return;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0) {
            return null;
        }
        byte[] bytes = in.readNBytes(len);
        if (bytes.length != len) {
            throw new java.io.EOFException("record truncated");
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
