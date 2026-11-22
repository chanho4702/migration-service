package com.platform.migrationservice.migration.confluence.archive.index;

import com.platform.migrationservice.migration.confluence.archive.ArchiveException;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;
import java.util.function.BiConsumer;

/**
 * 디스크 기반 정렬 색인: {@code long 키 → 고정 폭 페이로드}. 같은 키가 여러 번 들어올 수 있다
 * (역참조 "이 페이지의 첨부들" 같은 것).
 *
 * 왜 직접 만드나: 수백만~수천만 행을 HashMap에 올리면 힙이 데이터 크기를 따라 커진다(행당 수십~
 * 수백 바이트). 메모리 맵도 쓰지 않는다 — 주소 공간·페이지 캐시 압박을 운영자가 예측하기 어렵다.
 * 대신 고정 크기 버퍼로 정렬 런을 만들어 디스크에 내리고, 끝에 k-way 병합으로 정렬 파일 하나를
 * 만든다. 조회는 메모리의 희소 펜스(1,024행마다 키 하나) + 블록 한 번 읽기다.
 *
 * 힙: 쓰기 중 런 버퍼(행 수 × (8 + 폭) 바이트) + 병합 중 런당 64KB, 읽기 중 펜스(행 수/1,024 × 8).
 *
 * 같은 키의 행은 넣은 순서대로 돌려준다(런 안에서도 병합에서도 순서를 지킨다).
 */
public final class ExternalSortedIndex {

    private static final int MAGIC = 0x41_49_44_58; // "AIDX"
    private static final int FENCE_STRIDE = 1024;
    private static final int MERGE_FAN_IN = 64;
    private static final int IO_BUFFER = 64 * 1024;

    private ExternalSortedIndex() {
    }

    private record Cursor(int index, DataInputStream in, long key, byte[] payload) {
    }

    /** 색인 쓰기. {@link #finish()}를 부르기 전에는 읽을 수 없다. */
    public static final class Writer implements Closeable {

        private final Path target;
        private final Path runDir;
        private final int width;
        private final int runCapacity;
        private final long[] keys;
        private final byte[] payloads;
        private int size;
        private long sequence;
        private final List<Path> runs = new ArrayList<>();
        private boolean finished;

        /**
         * @param target      최종 정렬 파일
         * @param width       페이로드 폭(바이트)
         * @param runCapacity 런 버퍼 행 수 — 힙 사용량을 정한다
         */
        public Writer(Path target, int width, int runCapacity) {
            if (width <= 0 || runCapacity <= 0) {
                throw new IllegalArgumentException("width/runCapacity");
            }
            this.target = target;
            this.width = width;
            this.runCapacity = runCapacity;
            this.keys = new long[runCapacity];
            this.payloads = new byte[runCapacity * width];
            try {
                this.runDir = Files.createDirectories(target.resolveSibling(target.getFileName() + ".runs"));
            } catch (IOException e) {
                throw ArchiveException.io("색인 런 디렉터리", e);
            }
        }

        public void add(long key, byte[] payload) {
            if (payload.length != width) {
                throw new IllegalArgumentException("payload width");
            }
            if (size == runCapacity) {
                spill();
            }
            keys[size] = key;
            System.arraycopy(payload, 0, payloads, size * width, width);
            size++;
            sequence++;
        }

        public long count() {
            return sequence;
        }

        /** 런 버퍼를 정렬해 디스크에 내린다. 같은 키는 넣은 순서를 지킨다(안정 정렬). */
        private void spill() {
            if (size == 0) {
                return;
            }
            int[] order = stableOrder(keys, size);
            Path run = runDir.resolve("run-" + runs.size() + ".bin");
            try (DataOutputStream out = new DataOutputStream(
                    new BufferedOutputStream(Files.newOutputStream(run), IO_BUFFER))) {
                for (int i = 0; i < size; i++) {
                    int row = order[i];
                    out.writeLong(keys[row]);
                    out.write(payloads, row * width, width);
                }
            } catch (IOException e) {
                throw ArchiveException.io("색인 런 쓰기", e);
            }
            runs.add(run);
            size = 0;
        }

        /** 병합해 최종 파일을 만든다. 행 수를 돌려준다. */
        public long finish() {
            spill();
            try {
                List<Path> level = new ArrayList<>(runs);
                int pass = 0;
                while (level.size() > MERGE_FAN_IN) {
                    List<Path> next = new ArrayList<>();
                    for (int i = 0; i < level.size(); i += MERGE_FAN_IN) {
                        List<Path> group = level.subList(i, Math.min(level.size(), i + MERGE_FAN_IN));
                        Path merged = runDir.resolve("pass-" + pass + "-" + next.size() + ".bin");
                        merge(group, merged, false);
                        for (Path p : group) {
                            Files.deleteIfExists(p);
                        }
                        next.add(merged);
                    }
                    level = next;
                    pass++;
                }
                long rows = merge(level, target, true);
                for (Path p : level) {
                    Files.deleteIfExists(p);
                }
                Files.deleteIfExists(runDir);
                finished = true;
                return rows;
            } catch (IOException e) {
                throw ArchiveException.io("색인 병합", e);
            }
        }

        private long merge(List<Path> inputs, Path out, boolean withHeader) throws IOException {
            PriorityQueue<Cursor> queue = new PriorityQueue<>((a, b) -> {
                int c = Long.compare(a.key, b.key);
                // 같은 키는 앞 런(먼저 넣은 행)이 먼저 — 넣은 순서 보존
                return c != 0 ? c : Integer.compare(a.index, b.index);
            });
            List<DataInputStream> streams = new ArrayList<>();
            long rows = 0;
            try (DataOutputStream writer = new DataOutputStream(
                    new BufferedOutputStream(Files.newOutputStream(out), IO_BUFFER))) {
                if (withHeader) {
                    writer.writeInt(MAGIC);
                    writer.writeInt(width);
                    writer.writeLong(0L); // 행 수 — 끝에 다시 쓴다
                }
                for (int i = 0; i < inputs.size(); i++) {
                    DataInputStream in = new DataInputStream(
                            new BufferedInputStream(Files.newInputStream(inputs.get(i)), IO_BUFFER));
                    streams.add(in);
                    Cursor first = readCursor(i, in);
                    if (first != null) {
                        queue.add(first);
                    }
                }
                while (!queue.isEmpty()) {
                    Cursor c = queue.poll();
                    writer.writeLong(c.key);
                    writer.write(c.payload);
                    rows++;
                    Cursor next = readCursor(c.index, c.in);
                    if (next != null) {
                        queue.add(next);
                    }
                }
            } finally {
                for (DataInputStream s : streams) {
                    s.close();
                }
            }
            if (withHeader) {
                try (FileChannel ch = FileChannel.open(out, StandardOpenOption.WRITE)) {
                    ByteBuffer count = ByteBuffer.allocate(8).putLong(rows).flip();
                    ch.write(count, 8);
                }
            }
            return rows;

        }

        private Cursor readCursor(int index, DataInputStream in) throws IOException {
            long key;
            try {
                key = in.readLong();
            } catch (EOFException eof) {
                return null;
            }
            byte[] payload = new byte[width];
            in.readFully(payload);
            return new Cursor(index, in, key, payload);
        }

        @Override
        public void close() {
            if (!finished) {
                try {
                    for (Path run : runs) {
                        Files.deleteIfExists(run);
                    }
                    Files.deleteIfExists(runDir);
                } catch (IOException ignored) {
                    // 정리 실패는 작업 디렉터리 정리에서 다시 지운다
                }
            }
        }
    }

    /** 정렬된 키 배열의 안정 순열(병합 정렬). 같은 키는 원래 순서를 지킨다. */
    static int[] stableOrder(long[] keys, int size) {
        int[] order = new int[size];
        for (int i = 0; i < size; i++) {
            order[i] = i;
        }
        int[] buffer = new int[size];
        for (int width = 1; width < size; width <<= 1) {
            for (int lo = 0; lo < size - width; lo += width << 1) {
                int mid = lo + width;
                int hi = Math.min(lo + (width << 1), size);
                int i = lo;
                int j = mid;
                int k = lo;
                while (i < mid && j < hi) {
                    buffer[k++] = keys[order[j]] < keys[order[i]] ? order[j++] : order[i++];
                }
                while (i < mid) {
                    buffer[k++] = order[i++];
                }
                while (j < hi) {
                    buffer[k++] = order[j++];
                }
                System.arraycopy(buffer, lo, order, lo, hi - lo);
            }
        }
        return order;
    }

    /** 정렬 파일 읽기. 여러 스레드가 함께 써도 된다(위치 지정 읽기만 쓴다). */
    public static final class Reader implements Closeable {

        private static final int HEADER = 16;

        private final FileChannel channel;
        private final int width;
        private final int rowBytes;
        private final long rows;
        private final long[] fence;

        public Reader(Path file) {
            try {
                this.channel = FileChannel.open(file, StandardOpenOption.READ);
                ByteBuffer header = ByteBuffer.allocate(HEADER);
                readFully(header, 0);
                header.flip();
                if (header.getInt() != MAGIC) {
                    throw new ArchiveException(
                            com.platform.migrationservice.migration.confluence.archive.ArchiveCodes.INDEX_INCOMPLETE,
                            file.getFileName().toString());
                }
                this.width = header.getInt();
                this.rows = header.getLong();
                this.rowBytes = 8 + width;
                int fences = (int) ((rows + FENCE_STRIDE - 1) / FENCE_STRIDE);
                this.fence = new long[fences];
                ByteBuffer key = ByteBuffer.allocate(8);
                for (int i = 0; i < fences; i++) {
                    key.clear();
                    readFully(key, HEADER + (long) i * FENCE_STRIDE * rowBytes);
                    fence[i] = key.flip().getLong();
                }
            } catch (IOException e) {
                throw ArchiveException.io("색인 열기", e);
            }
        }

        public long rows() {
            return rows;
        }

        /** 키가 같은 모든 행의 페이로드(넣은 순서). */
        public List<byte[]> lookup(long key) {
            List<byte[]> out = new ArrayList<>();
            scan(key, key, (k, p) -> out.add(p));
            return out;
        }

        /** [from, to] 범위의 행을 키 순서로 흘린다. 버퍼는 블록 단위라 범위가 커도 힙은 일정하다. */
        public void scan(long from, long to, BiConsumer<Long, byte[]> sink) {
            if (rows == 0 || from > to) {
                return;
            }
            // 펜스에서 from 이하인 마지막 블록을 찾는다. 같은 키가 블록 경계를 넘어 앞 블록에 걸칠 수
            // 있어 "from보다 작은" 펜스를 기준으로 한 칸 앞에서 시작한다.
            int lo = 0;
            int hi = fence.length - 1;
            int start = 0;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                if (fence[mid] < from) {
                    start = mid;
                    lo = mid + 1;
                } else {
                    hi = mid - 1;
                }
            }
            long row = (long) start * FENCE_STRIDE;
            ByteBuffer block = ByteBuffer.allocate(FENCE_STRIDE * rowBytes);
            try {
                while (row < rows) {
                    int count = (int) Math.min(FENCE_STRIDE, rows - row);
                    block.clear().limit(count * rowBytes);
                    readFully(block, HEADER + row * rowBytes);
                    block.flip();
                    for (int i = 0; i < count; i++) {
                        long k = block.getLong();
                        if (k > to) {
                            return;
                        }
                        if (k >= from) {
                            byte[] payload = new byte[width];
                            block.get(payload);
                            sink.accept(k, payload);
                        } else {
                            block.position(block.position() + width);
                        }
                    }
                    row += count;
                }
            } catch (IOException e) {
                throw ArchiveException.io("색인 읽기", e);
            }
        }

        private void readFully(ByteBuffer buffer, long position) throws IOException {
            long pos = position;
            while (buffer.hasRemaining()) {
                int n = channel.read(buffer, pos);
                if (n < 0) {
                    throw new EOFException("index truncated");
                }
                pos += n;
            }
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }
}
