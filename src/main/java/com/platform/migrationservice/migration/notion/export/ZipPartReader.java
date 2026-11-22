package com.platform.migrationservice.migration.notion.export;

import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import static com.platform.migrationservice.migration.notion.export.NotionExportErrorCode.ARCHIVE_CORRUPT;
import static com.platform.migrationservice.migration.notion.export.NotionExportErrorCode.ARCHIVE_LIMIT_EXCEEDED;
import static com.platform.migrationservice.migration.notion.export.NotionExportErrorCode.ARCHIVE_UNSUPPORTED;

/**
 * zip 파트 하나를 <b>중앙 디렉터리 스트리밍</b>으로 훑고, 엔트리를 위치 지정으로 연다.
 *
 * <h2>왜 Commons Compress {@code ZipFile}을 쓰지 않는가</h2>
 * {@code ZipFile}은 열 때 중앙 디렉터리 전체를 {@code ZipArchiveEntry} 객체로 힙에 올린다(엔트리당
 * 수백 바이트). 노션 2TB 내보내기는 파트당 엔트리가 수백만이라 그것만으로 GB 단위가 된다. 여기서는
 * 중앙 디렉터리를 버퍼 하나로 순차 읽기만 하고 엔트리마다 콜백을 부른 뒤 버린다 — 힙은 엔트리 수와
 * 무관하다. 색인(경로 → 좌표)을 어디에 둘지는 {@link NotionExportIndex} 구현이 정한다.
 *
 * <h2>지원 범위</h2>
 * Zip64(EOCD 로케이터·확장 필드), UTF-8 플래그 + Info-ZIP 유니코드 경로(0x7075) + CP437 폴백,
 * STORED/DEFLATED. 분할 디스크(.z01)와 암호화 엔트리는 거부한다(노션은 독립 zip 여러 개로 나눈다).
 *
 * <h2>폭탄 가드</h2>
 * 중앙 디렉터리 단계에서 엔트리 수·선언 크기·압축률을 검사하고, 읽는 단계에서 실제 압축 해제
 * 바이트가 선언 크기를 넘는 순간 끊는다(선언을 속인 엔트리). 끝에서 CRC-32를 대조한다.
 */
public final class ZipPartReader {

    private static final int EOCD_SIG = 0x06054b50;
    private static final int ZIP64_EOCD_SIG = 0x06064b50;
    private static final int ZIP64_LOCATOR_SIG = 0x07064b50;
    private static final int CENTRAL_SIG = 0x02014b50;
    private static final int LOCAL_SIG = 0x04034b50;
    private static final int EOCD_MIN = 22;
    private static final int MAX_COMMENT = 0xFFFF;
    private static final long U32 = 0xFFFFFFFFL;
    private static final int READ_BUFFER = 64 * 1024;
    private static final Charset CP437 = Charset.forName("IBM437");

    private final int part;
    private final ArchiveSource source;
    private final NotionExportLimits limits;
    private final long size;
    private final long centralOffset;
    private final long centralSize;
    private final long entryCount;

    public ZipPartReader(int part, ArchiveSource source, NotionExportLimits limits) throws IOException {
        this.part = part;
        this.source = source;
        this.limits = limits;
        this.size = source.size();
        long[] directory = locateCentralDirectory();
        this.centralOffset = directory[0];
        this.centralSize = directory[1];
        this.entryCount = directory[2];
        if (entryCount > limits.maxEntriesPerPart()) {
            throw new NotionExportException(ARCHIVE_LIMIT_EXCEEDED,
                    "part " + part + " entries " + entryCount + " > " + limits.maxEntriesPerPart());
        }
    }

    public int part() {
        return part;
    }

    public long entryCount() {
        return entryCount;
    }

    /** 중앙 디렉터리 엔트리 하나. 콜백이 끝나면 버려진다 — 들고 있지 말 것. */
    public record CentralEntry(String name, boolean nameFallback, boolean directory, boolean encrypted,
                               ZipEntryLocator locator) {
    }

    /** 중앙 디렉터리를 처음부터 끝까지 순차로 훑는다. 몇 번을 다시 불러도 된다(상태 없음). */
    public void forEachEntry(Consumer<CentralEntry> consumer) throws IOException {
        SequentialReader in = new SequentialReader(centralOffset, centralOffset + centralSize);
        for (long index = 0; index < entryCount; index++) {
            ByteBuffer header = in.read(46);
            if (header.getInt(0) != CENTRAL_SIG) {
                throw new NotionExportException(ARCHIVE_CORRUPT, "part " + part + " central header " + index);
            }
            int flags = Short.toUnsignedInt(header.getShort(8));
            int method = Short.toUnsignedInt(header.getShort(10));
            long crc = Integer.toUnsignedLong(header.getInt(16));
            long compressed = Integer.toUnsignedLong(header.getInt(20));
            long uncompressed = Integer.toUnsignedLong(header.getInt(24));
            int nameLength = Short.toUnsignedInt(header.getShort(28));
            int extraLength = Short.toUnsignedInt(header.getShort(30));
            int commentLength = Short.toUnsignedInt(header.getShort(32));
            int disk = Short.toUnsignedInt(header.getShort(34));
            long localOffset = Integer.toUnsignedLong(header.getInt(42));
            if (nameLength > limits.maxNameBytes()) {
                throw new NotionExportException(ARCHIVE_LIMIT_EXCEEDED, "part " + part + " name length " + nameLength);
            }
            byte[] nameBytes = bytes(in.read(nameLength));
            ByteBuffer extra = in.read(extraLength);
            in.skip(commentLength);

            // Zip64 확장 필드: 헤더 값이 0xFFFFFFFF인 것만, 정해진 순서로 실린다.
            ByteBuffer zip64 = findExtra(extra, 0x0001);
            if (zip64 != null) {
                if (uncompressed == U32) {
                    uncompressed = zip64.getLong();
                }
                if (compressed == U32) {
                    compressed = zip64.getLong();
                }
                if (localOffset == U32) {
                    localOffset = zip64.getLong();
                }
            }
            if (disk != 0 && disk != 0xFFFF) {
                throw new NotionExportException(ARCHIVE_UNSUPPORTED, "part " + part + " multi-disk entry");
            }
            String name;
            boolean fallback = false;
            ByteBuffer unicodePath = findExtra(extra, 0x7075);
            if ((flags & 0x0800) != 0) {
                name = new String(nameBytes, StandardCharsets.UTF_8);
            } else if (unicodePath != null && unicodePath.remaining() > 5) {
                unicodePath.position(unicodePath.position() + 5); // version(1) + crc32(4)
                name = new String(bytes(unicodePath), StandardCharsets.UTF_8);
            } else {
                // 플래그 없이 UTF-8을 쓰는 도구가 많다. 엄격 디코드가 성공하면 UTF-8로 본다.
                String strict = strictUtf8(nameBytes);
                if (strict != null) {
                    name = strict;
                } else {
                    name = new String(nameBytes, CP437);
                    fallback = true;
                }
            }
            boolean directory = name.endsWith("/") || name.endsWith("\\");
            boolean encrypted = (flags & 0x0001) != 0;
            if (!directory) {
                guard(name, uncompressed, compressed, method, encrypted);
            }
            consumer.accept(new CentralEntry(name, fallback, directory, encrypted,
                    new ZipEntryLocator(part, localOffset, compressed, uncompressed, method, crc)));
        }
    }

    /**
     * 엔트리 바이트를 스트림으로 연다. 선언 크기를 넘는 압축 해제·CRC 불일치는 {@link IOException}
     * ({@link NotionExportException}을 원인으로)으로 끊는다.
     */
    public InputStream open(ZipEntryLocator locator) throws IOException {
        if (locator.part() != part) {
            throw new IllegalArgumentException("locator belongs to another part");
        }
        if (locator.localHeaderOffset() < 0 || locator.localHeaderOffset() + 30 > size) {
            throw new NotionExportException(ARCHIVE_CORRUPT, "part " + part + " local offset out of range");
        }
        ByteBuffer local = readFully(locator.localHeaderOffset(), 30);
        if (local.getInt(0) != LOCAL_SIG) {
            throw new NotionExportException(ARCHIVE_CORRUPT, "part " + part + " local header @" + locator.localHeaderOffset());
        }
        int nameLength = Short.toUnsignedInt(local.getShort(26));
        int extraLength = Short.toUnsignedInt(local.getShort(28));
        long dataStart = locator.localHeaderOffset() + 30 + nameLength + extraLength;
        if (dataStart + locator.compressedSize() > size) {
            throw new NotionExportException(ARCHIVE_CORRUPT, "part " + part + " entry data out of range");
        }
        InputStream raw = new RangeInputStream(dataStart, dataStart + locator.compressedSize());
        InputStream decoded = switch (locator.method()) {
            case 0 -> raw;
            case 8 -> new InflaterInputStream(raw, new Inflater(true), READ_BUFFER) {
                @Override
                public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        inf.end();
                    }
                }
            };
            default -> throw new NotionExportException(ARCHIVE_UNSUPPORTED,
                    "part " + part + " compression method " + locator.method());
        };
        return new VerifyingInputStream(decoded, locator.size(), locator.crc32());
    }

    /**
     * 좌표의 로컬 헤더에서 엔트리 이름을 읽는다(원장에 경로를 따로 싣지 않으려고 — 좌표만 있으면 된다).
     * 이름 해석 규칙은 중앙 디렉터리와 같다(UTF-8 플래그 → 0x7075 → 엄격 UTF-8 → CP437).
     */
    public String localName(ZipEntryLocator locator) throws IOException {
        if (locator.part() != part || locator.localHeaderOffset() < 0 || locator.localHeaderOffset() + 30 > size) {
            throw new NotionExportException(ARCHIVE_CORRUPT, "part " + part + " local offset out of range");
        }
        ByteBuffer local = readFully(locator.localHeaderOffset(), 30);
        if (local.getInt(0) != LOCAL_SIG) {
            throw new NotionExportException(ARCHIVE_CORRUPT, "part " + part + " local header @" + locator.localHeaderOffset());
        }
        int flags = Short.toUnsignedInt(local.getShort(6));
        int nameLength = Short.toUnsignedInt(local.getShort(26));
        int extraLength = Short.toUnsignedInt(local.getShort(28));
        if (nameLength > limits.maxNameBytes()) {
            throw new NotionExportException(ARCHIVE_LIMIT_EXCEEDED, "part " + part + " name length " + nameLength);
        }
        ByteBuffer rest = readFully(locator.localHeaderOffset() + 30, nameLength + extraLength);
        byte[] nameBytes = new byte[nameLength];
        rest.get(nameBytes);
        ByteBuffer extra = rest.slice().order(ByteOrder.LITTLE_ENDIAN);
        if ((flags & 0x0800) != 0) {
            return new String(nameBytes, StandardCharsets.UTF_8);
        }
        ByteBuffer unicodePath = findExtra(extra, 0x7075);
        if (unicodePath != null && unicodePath.remaining() > 5) {
            unicodePath.position(unicodePath.position() + 5);
            return new String(bytes(unicodePath), StandardCharsets.UTF_8);
        }
        String strict = strictUtf8(nameBytes);
        return strict != null ? strict : new String(nameBytes, CP437);
    }

    private void guard(String name, long uncompressed, long compressed, int method, boolean encrypted) {
        if (encrypted) {
            throw new NotionExportException(ARCHIVE_UNSUPPORTED, "part " + part + " encrypted entry");
        }
        if (method != 0 && method != 8) {
            throw new NotionExportException(ARCHIVE_UNSUPPORTED, "part " + part + " method " + method);
        }
        if (uncompressed > limits.maxEntryBytes()) {
            throw new NotionExportException(ARCHIVE_LIMIT_EXCEEDED,
                    "part " + part + " entry size " + uncompressed + " > " + limits.maxEntryBytes());
        }
        if (uncompressed >= limits.ratioFloorBytes()
                && uncompressed > Math.max(compressed, 1) * limits.maxCompressionRatio()) {
            throw new NotionExportException(ARCHIVE_LIMIT_EXCEEDED,
                    "part " + part + " compression ratio " + (uncompressed / Math.max(compressed, 1)));
        }
        if (method == 0 && uncompressed != compressed) {
            throw new NotionExportException(ARCHIVE_CORRUPT, "part " + part + " stored size mismatch");
        }
    }

    /** EOCD(필요하면 Zip64 EOCD)를 찾아 [중앙 디렉터리 오프셋, 크기, 엔트리 수]를 돌려준다. */
    private long[] locateCentralDirectory() throws IOException {
        if (size < EOCD_MIN) {
            throw new NotionExportException(ARCHIVE_CORRUPT, "part " + part + " too small");
        }
        int tailLength = (int) Math.min(size, EOCD_MIN + MAX_COMMENT);
        long tailStart = size - tailLength;
        ByteBuffer tail = readFully(tailStart, tailLength);
        int eocd = -1;
        for (int index = tailLength - EOCD_MIN; index >= 0; index--) {
            if (tail.getInt(index) == EOCD_SIG
                    && index + EOCD_MIN + Short.toUnsignedInt(tail.getShort(index + 20)) == tailLength) {
                eocd = index;
                break;
            }
        }
        if (eocd < 0) {
            throw new NotionExportException(ARCHIVE_CORRUPT, "part " + part + " end of central directory not found");
        }
        int diskNumber = Short.toUnsignedInt(tail.getShort(eocd + 4));
        int centralDisk = Short.toUnsignedInt(tail.getShort(eocd + 6));
        long entries = Short.toUnsignedInt(tail.getShort(eocd + 10));
        long centralSizeValue = Integer.toUnsignedLong(tail.getInt(eocd + 12));
        long centralOffsetValue = Integer.toUnsignedLong(tail.getInt(eocd + 16));
        long eocdPosition = tailStart + eocd;

        boolean zip64 = entries == 0xFFFF || centralSizeValue == U32 || centralOffsetValue == U32;
        if (eocdPosition >= 20) {
            ByteBuffer locator = readFully(eocdPosition - 20, 20);
            if (locator.getInt(0) == ZIP64_LOCATOR_SIG) {
                long zip64Offset = locator.getLong(8);
                if (zip64Offset < 0 || zip64Offset + 56 > size) {
                    throw new NotionExportException(ARCHIVE_CORRUPT, "part " + part + " zip64 eocd out of range");
                }
                ByteBuffer record = readFully(zip64Offset, 56);
                if (record.getInt(0) != ZIP64_EOCD_SIG) {
                    throw new NotionExportException(ARCHIVE_CORRUPT, "part " + part + " zip64 eocd signature");
                }
                diskNumber = record.getInt(16);
                centralDisk = record.getInt(20);
                entries = record.getLong(32);
                centralSizeValue = record.getLong(40);
                centralOffsetValue = record.getLong(48);
                zip64 = false;
            }
        }
        if (zip64) {
            throw new NotionExportException(ARCHIVE_CORRUPT, "part " + part + " zip64 locator missing");
        }
        if (diskNumber != 0 || centralDisk != 0) {
            throw new NotionExportException(ARCHIVE_UNSUPPORTED, "part " + part + " split archive");
        }
        if (entries < 0 || centralSizeValue < 0 || centralOffsetValue < 0
                || centralOffsetValue + centralSizeValue > size) {
            throw new NotionExportException(ARCHIVE_CORRUPT, "part " + part + " central directory out of range");
        }
        return new long[]{centralOffsetValue, centralSizeValue, entries};
    }

    private ByteBuffer readFully(long position, int length) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        long cursor = position;
        while (buffer.hasRemaining()) {
            int read = source.read(buffer, cursor);
            if (read < 0) {
                throw new NotionExportException(ARCHIVE_CORRUPT, "part " + part + " truncated @" + cursor,
                        new EOFException());
            }
            cursor += read;
        }
        buffer.flip();
        return buffer;
    }

    private static ByteBuffer findExtra(ByteBuffer extra, int headerId) {
        ByteBuffer view = extra.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        while (view.remaining() >= 4) {
            int id = Short.toUnsignedInt(view.getShort());
            int length = Short.toUnsignedInt(view.getShort());
            if (length > view.remaining()) {
                return null;
            }
            if (id == headerId) {
                ByteBuffer field = view.slice(view.position(), length).order(ByteOrder.LITTLE_ENDIAN);
                return field;
            }
            view.position(view.position() + length);
        }
        return null;
    }

    private static byte[] bytes(ByteBuffer buffer) {
        byte[] out = new byte[buffer.remaining()];
        buffer.duplicate().get(out);
        return out;
    }

    private static String strictUtf8(byte[] value) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(value))
                    .toString();
        } catch (CharacterCodingException exception) {
            return null;
        }
    }

    /** 중앙 디렉터리를 64KiB 창으로 순차 읽기. 레코드가 창 경계에 걸쳐도 이어 붙인다. */
    private final class SequentialReader {
        private final long end;
        private long position;
        private ByteBuffer window = ByteBuffer.allocate(0);

        private SequentialReader(long start, long end) {
            this.position = start;
            this.end = end;
        }

        private ByteBuffer read(int length) throws IOException {
            ensure(length);
            ByteBuffer slice = window.slice(window.position(), length).order(ByteOrder.LITTLE_ENDIAN);
            window.position(window.position() + length);
            return slice;
        }

        private void skip(int length) throws IOException {
            ensure(length);
            window.position(window.position() + length);
        }

        private void ensure(int length) throws IOException {
            if (window.remaining() >= length) {
                return;
            }
            int keep = window.remaining();
            long available = end - position;
            if (keep + available < length) {
                throw new NotionExportException(ARCHIVE_CORRUPT, "part " + part + " central directory truncated");
            }
            int capacity = Math.max(READ_BUFFER, length);
            int fill = (int) Math.min(capacity - keep, available);
            ByteBuffer next = ByteBuffer.allocate(keep + fill).order(ByteOrder.LITTLE_ENDIAN);
            next.put(window);
            ByteBuffer chunk = readFully(position, fill);
            next.put(chunk);
            position += fill;
            next.flip();
            window = next;
        }
    }

    /** [start, end) 바이트만 내주는 스트림. 위치 지정 읽기라 다른 엔트리 읽기와 간섭이 없다. */
    private final class RangeInputStream extends InputStream {
        private final long end;
        private long position;

        private RangeInputStream(long start, long end) {
            this.position = start;
            this.end = end;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int read = read(one, 0, 1);
            return read < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] target, int offset, int length) throws IOException {
            if (position >= end) {
                return -1;
            }
            int wanted = (int) Math.min(length, end - position);
            ByteBuffer buffer = ByteBuffer.wrap(target, offset, wanted);
            int read = source.read(buffer, position);
            if (read < 0) {
                throw new NotionExportException(ARCHIVE_CORRUPT, "part " + part + " truncated entry data",
                        new EOFException());
            }
            position += read;
            return read;
        }
    }

    /** 선언 크기 초과 차단 + 끝에서 크기·CRC 대조. */
    private final class VerifyingInputStream extends FilterInputStream {
        private final long expectedSize;
        private final long expectedCrc;
        private final CRC32 crc = new CRC32();
        private long produced;
        private boolean verified;

        private VerifyingInputStream(InputStream in, long expectedSize, long expectedCrc) {
            super(in);
            this.expectedSize = expectedSize;
            this.expectedCrc = expectedCrc;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int read = read(one, 0, 1);
            return read < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] target, int offset, int length) throws IOException {
            if (verified) {
                return -1;
            }
            int read = in.read(target, offset, length);
            if (read < 0) {
                verify();
                return -1;
            }
            produced += read;
            if (produced > expectedSize) {
                throw new IOException(new NotionExportException(ARCHIVE_LIMIT_EXCEEDED,
                        "part " + part + " entry inflates beyond declared size " + expectedSize));
            }
            crc.update(target, offset, read);
            return read;
        }

        @Override
        public long skip(long n) throws IOException {
            byte[] scratch = new byte[(int) Math.min(n, READ_BUFFER)];
            long skipped = 0;
            while (skipped < n) {
                int read = read(scratch, 0, (int) Math.min(scratch.length, n - skipped));
                if (read < 0) {
                    break;
                }
                skipped += read;
            }
            return skipped;
        }

        private void verify() throws IOException {
            verified = true;
            if (produced != expectedSize) {
                throw new IOException(new NotionExportException(ARCHIVE_CORRUPT,
                        "part " + part + " entry size " + produced + " != declared " + expectedSize));
            }
            if (crc.getValue() != expectedCrc) {
                throw new IOException(new NotionExportException(ARCHIVE_CORRUPT, "part " + part + " entry crc mismatch"));
            }
        }

        @Override
        public boolean markSupported() {
            return false;
        }
    }
}
