package com.platform.migrationservice.migration.source;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.function.Predicate;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * zip 중앙 디렉터리를 **흘려 읽는** 최소 판독기(원본 판별 전용, W0). {@code java.util.zip.ZipFile}은 중앙
 * 디렉터리 전체를 메모리에 올리는데, 엔트리 수천만 개짜리 2TB 백업이면 그것만 수백 MB다. 여기서는 끝의
 * EOCD(·ZIP64)를 찾아 엔트리 레코드를 차례로 읽으며 조건에 맞는 첫 엔트리에서 멈춘다. 압축을 풀지 않는다.
 *
 * <p>W4의 아카이브 파서는 Commons Compress를 쓴다 — 이 클래스는 판별(어떤 원본인가)만 한다.
 */
public final class ZipCentralDirectory {

    private static final int EOCD_SIG = 0x06054b50;
    private static final int ZIP64_LOCATOR_SIG = 0x07064b50;
    private static final int ZIP64_EOCD_SIG = 0x06064b50;
    private static final int CEN_SIG = 0x02014b50;
    private static final int LOC_SIG = 0x04034b50;

    private ZipCentralDirectory() {
    }

    /** 엔트리 하나의 중앙 디렉터리 정보. */
    public record Entry(String name, long compressedSize, long size, int method, long localHeaderOffset) {
    }

    /** 끝을 못 찾았다·잘렸다 — zip이 아니거나 깨졌다. */
    public static final class NotAZipException extends IOException {
        public NotAZipException(String message) {
            super(message);
        }
    }

    /**
     * 엔트리를 차례로 훑어 visitor가 true를 돌려주면 멈춘다. 최대 maxEntries개까지만 본다.
     *
     * @return 훑은 엔트리 수
     */
    public static long scan(Path zip, long maxEntries, Predicate<Entry> visitor) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(zip.toFile(), "r")) {
            long[] cen = locateCentralDirectory(file);
            long offset = cen[0];
            long count = cen[1];
            long seen = 0;
            byte[] fixed = new byte[46];
            while (seen < count && seen < maxEntries) {
                file.seek(offset);
                file.readFully(fixed);
                ByteBuffer b = ByteBuffer.wrap(fixed).order(ByteOrder.LITTLE_ENDIAN);
                if (b.getInt(0) != CEN_SIG) {
                    throw new NotAZipException("central directory record expected");
                }
                int flags = Short.toUnsignedInt(b.getShort(8));
                int method = Short.toUnsignedInt(b.getShort(10));
                long csize = Integer.toUnsignedLong(b.getInt(20));
                long usize = Integer.toUnsignedLong(b.getInt(24));
                int nameLen = Short.toUnsignedInt(b.getShort(28));
                int extraLen = Short.toUnsignedInt(b.getShort(30));
                int commentLen = Short.toUnsignedInt(b.getShort(32));
                long local = Integer.toUnsignedLong(b.getInt(42));
                byte[] nameBytes = new byte[nameLen];
                file.readFully(nameBytes);
                byte[] extra = new byte[extraLen];
                file.readFully(extra);
                long[] z64 = zip64(extra, usize == 0xFFFFFFFFL, csize == 0xFFFFFFFFL, local == 0xFFFFFFFFL);
                if (usize == 0xFFFFFFFFL) {
                    usize = z64[0];
                }
                if (csize == 0xFFFFFFFFL) {
                    csize = z64[1];
                }
                if (local == 0xFFFFFFFFL) {
                    local = z64[2];
                }
                Charset charset = (flags & 0x800) != 0 ? StandardCharsets.UTF_8 : Charset.forName("IBM437");
                Entry entry = new Entry(new String(nameBytes, charset), csize, usize, method, local);
                seen++;
                if (visitor.test(entry)) {
                    return seen;
                }
                offset += 46L + nameLen + extraLen + commentLen;
            }
            return seen;
        }
    }

    /** 작은 엔트리(설명 파일 등)의 내용을 읽는다. maxBytes를 넘으면 잘라 읽는다. */
    public static byte[] read(Path zip, Entry entry, int maxBytes) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(zip.toFile(), "r")) {
            byte[] header = new byte[30];
            file.seek(entry.localHeaderOffset());
            file.readFully(header);
            ByteBuffer b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
            if (b.getInt(0) != LOC_SIG) {
                throw new NotAZipException("local header expected");
            }
            int nameLen = Short.toUnsignedInt(b.getShort(26));
            int extraLen = Short.toUnsignedInt(b.getShort(28));
            file.seek(entry.localHeaderOffset() + 30 + nameLen + extraLen);
            int toRead = (int) Math.min(entry.compressedSize(), Math.max(maxBytes, 64 * 1024));
            byte[] data = new byte[toRead];
            file.readFully(data);
            if (entry.method() == 0) {
                return data.length <= maxBytes ? data : java.util.Arrays.copyOf(data, maxBytes);
            }
            if (entry.method() != 8) {
                throw new IOException("unsupported zip compression method " + entry.method());
            }
            Inflater inflater = new Inflater(true);
            try {
                inflater.setInput(data);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                while (!inflater.finished() && out.size() < maxBytes) {
                    int n = inflater.inflate(buffer);
                    if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                        break;
                    }
                    out.write(buffer, 0, n);
                }
                byte[] result = out.toByteArray();
                return result.length <= maxBytes ? result : java.util.Arrays.copyOf(result, maxBytes);
            } catch (DataFormatException e) {
                throw new IOException("corrupt zip entry", e);
            } finally {
                inflater.end();
            }
        }
    }

    /** @return {중앙 디렉터리 시작 오프셋, 엔트리 수} */
    private static long[] locateCentralDirectory(RandomAccessFile file) throws IOException {
        long length = file.length();
        int tail = (int) Math.min(length, 65_557L);
        if (tail < 22) {
            throw new NotAZipException("too small for a zip");
        }
        byte[] buffer = new byte[tail];
        file.seek(length - tail);
        file.readFully(buffer);
        ByteBuffer b = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = tail - 22; i >= 0; i--) {
            if (b.getInt(i) != EOCD_SIG) {
                continue;
            }
            long entries = Short.toUnsignedInt(b.getShort(i + 10));
            long cenOffset = Integer.toUnsignedLong(b.getInt(i + 16));
            if ((entries == 0xFFFF || cenOffset == 0xFFFFFFFFL) && i >= 20 && b.getInt(i - 20) == ZIP64_LOCATOR_SIG) {
                long z64Offset = b.getLong(i - 20 + 8);
                byte[] rec = new byte[56];
                file.seek(z64Offset);
                file.readFully(rec);
                ByteBuffer z = ByteBuffer.wrap(rec).order(ByteOrder.LITTLE_ENDIAN);
                if (z.getInt(0) != ZIP64_EOCD_SIG) {
                    throw new NotAZipException("zip64 end record expected");
                }
                entries = z.getLong(32);
                cenOffset = z.getLong(48);
            }
            return new long[]{cenOffset, entries};
        }
        throw new NotAZipException("end of central directory not found");
    }

    private static long[] zip64(byte[] extra, boolean needSize, boolean needCsize, boolean needOffset) {
        long[] values = new long[3];
        ByteBuffer b = ByteBuffer.wrap(extra).order(ByteOrder.LITTLE_ENDIAN);
        int pos = 0;
        while (pos + 4 <= extra.length) {
            int id = Short.toUnsignedInt(b.getShort(pos));
            int size = Short.toUnsignedInt(b.getShort(pos + 2));
            if (id == 0x0001) {
                int p = pos + 4;
                if (needSize && p + 8 <= pos + 4 + size) {
                    values[0] = b.getLong(p);
                    p += 8;
                }
                if (needCsize && p + 8 <= pos + 4 + size) {
                    values[1] = b.getLong(p);
                    p += 8;
                }
                if (needOffset && p + 8 <= pos + 4 + size) {
                    values[2] = b.getLong(p);
                }
                return values;
            }
            pos += 4 + size;
        }
        return values;
    }
}
