package com.platform.migrationservice.migration.confluence.archive.source;

import com.platform.migrationservice.migration.confluence.archive.ArchiveCodes;
import com.platform.migrationservice.migration.confluence.archive.ArchiveException;
import com.platform.migrationservice.migration.confluence.archive.ArchiveIssue;
import com.platform.migrationservice.migration.confluence.archive.ArchiveLimits;
import com.platform.migrationservice.migration.confluence.archive.index.ExternalSortedIndex;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.CharBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * {@link SeekableByteChannel} 위의 zip(ZIP64 포함) 읽기. 마운트 파일이든 S3 Range 채널이든 같다.
 *
 * <h2>왜 Commons Compress {@code ZipFile}을 쓰지 않나</h2>
 * {@code ZipFile}은 중앙 디렉터리 전체를 {@code ZipArchiveEntry} 객체 + 이름 맵으로 힙에 올린다(엔트리당
 * 수백 바이트). 첨부 3천만 개짜리 2TB 백업이면 그것만으로 힙 수 GB다 — "힙이 데이터 크기와 무관"
 * (브리프 §1)을 지킬 수 없다. 그래서 중앙 디렉터리를 한 번 스트리밍으로 훑어 {@code 이름 해시 → 레코드 오프셋}을
 * 디스크 정렬 색인({@link ExternalSortedIndex})에 적고, 조회 때 레코드를 다시 읽어 이름을 대조한다.
 * 읽기는 STORED·DEFLATED만 지원한다(컨플루언스 내보내기가 쓰는 두 가지). 그 밖은 엔트리 단위 오류다.
 *
 * <h2>보안 검사</h2>
 * 스캔 때: 엔트리 수 상한, 이름 안전 검사(zip slip), 심볼릭 링크 엔트리, 선언 크기 합 상한, 선언 비율 폭탄.
 * 읽을 때: 실제로 풀린 바이트가 선언 크기·엔트리 상한을 넘으면 즉시 중단(선언을 속이는 폭탄), 끝에서 CRC 대조.
 * 암호화 엔트리는 열 때 실패한다(지원하지 않음 — 시작 전 차단은 호출부가 entities.xml로 판정).
 *
 * <h2>재사용</h2>
 * 색인은 작업 디렉터리에 남고, 아카이브 크기·중앙 디렉터리 위치가 같으면 다음 실행이 다시 훑지 않는다.
 */
public final class ZipArchiveSource implements ArchiveSource {

    private static final int EOCD_SIG = 0x06054b50;
    private static final int ZIP64_LOCATOR_SIG = 0x07064b50;
    private static final int ZIP64_EOCD_SIG = 0x06064b50;
    private static final int CEN_SIG = 0x02014b50;
    private static final int LOC_SIG = 0x04034b50;
    private static final int CEN_FIXED = 46;
    private static final int LOC_FIXED = 30;
    private static final int MAX_EOCD_SEARCH = 0xFFFF + 22;
    private static final int METHOD_STORED = 0;
    private static final int METHOD_DEFLATED = 8;
    private static final int FLAG_ENCRYPTED = 1;
    private static final int FLAG_UTF8 = 1 << 11;
    private static final int ROOT_CANDIDATE_LIMIT = 64;
    private static final Charset CP437 = Charset.forName("IBM437");

    private final SeekableByteChannel channel;
    private final String label;
    private final ArchiveLimits limits;
    private final ExternalSortedIndex.Reader index;
    private final List<String> shallowNames;
    private final List<ArchiveIssue> issues = Collections.synchronizedList(new ArrayList<>());
    private final AtomicLong issueCount = new AtomicLong();

    /**
     * @param workDir 이 아카이브 전용 작업 디렉터리(색인 파일이 남는다)
     */
    public ZipArchiveSource(SeekableByteChannel channel, String label, Path workDir, ArchiveLimits limits) {
        this.channel = channel;
        this.label = label;
        this.limits = limits;
        try {
            Files.createDirectories(workDir);
            Directory directory = locateDirectory();
            Path indexFile = workDir.resolve("zip-entries.idx");
            Path marker = workDir.resolve("zip-entries.properties");
            Path shallowFile = workDir.resolve("zip-shallow.txt");
            // 위치(label)도 지문에 넣는다 — 작업 디렉터리가 재사용돼도(잡 id 재사용·다른 원본) 남의 색인을 집지 않게.
            String version = channel instanceof RangeSeekableByteChannel r && r.versionTag() != null
                    ? ":" + r.versionTag() : "";
            String fingerprint = label + version + ":" + channel.size() + ":" + directory.offset + ":"
                    + directory.size + ":" + directory.entries;
            if (!reusable(marker, fingerprint) || !Files.exists(indexFile) || !Files.exists(shallowFile)) {
                List<String> shallow = scan(directory, indexFile);
                Files.write(shallowFile, shallow, StandardCharsets.UTF_8);
                Properties props = new Properties();
                props.setProperty("fingerprint", fingerprint);
                props.setProperty("issues", Long.toString(issueCount.get()));
                try (var out = Files.newOutputStream(marker)) {
                    props.store(out, "zip entry index");
                }
            }
            this.shallowNames = List.copyOf(Files.readAllLines(shallowFile, StandardCharsets.UTF_8));
            this.index = new ExternalSortedIndex.Reader(indexFile);
        } catch (IOException e) {
            throw ArchiveException.io(label, e);
        }
    }

    private static boolean reusable(Path marker, String fingerprint) throws IOException {
        if (!Files.exists(marker)) {
            return false;
        }
        Properties props = new Properties();
        try (var in = Files.newInputStream(marker)) {
            props.load(in);
        }
        return fingerprint.equals(props.getProperty("fingerprint"));
    }

    private record Directory(long offset, long size, long entries) {
    }

    /** EOCD(+ZIP64 EOCD)에서 중앙 디렉터리 위치를 읽는다. */
    private Directory locateDirectory() throws IOException {
        long fileSize = channel.size();
        if (fileSize < 22) {
            throw new ArchiveException(ArchiveCodes.ZIP_CORRUPT, label + " too small");
        }
        int tailLen = (int) Math.min(fileSize, MAX_EOCD_SEARCH);
        ByteBuffer tail = readAt(fileSize - tailLen, tailLen);
        int eocd = -1;
        for (int i = tailLen - 22; i >= 0; i--) {
            if (tail.getInt(i) == EOCD_SIG) {
                eocd = i;
                break;
            }
        }
        if (eocd < 0) {
            throw new ArchiveException(ArchiveCodes.ZIP_CORRUPT, label + " no end of central directory");
        }
        long entries = Short.toUnsignedLong(tail.getShort(eocd + 10));
        long cdSize = Integer.toUnsignedLong(tail.getInt(eocd + 12));
        long cdOffset = Integer.toUnsignedLong(tail.getInt(eocd + 16));
        long eocdAbs = fileSize - tailLen + eocd;
        if (eocdAbs >= 20) {
            ByteBuffer locator = readAt(eocdAbs - 20, 20);
            if (locator.getInt(0) == ZIP64_LOCATOR_SIG) {
                long zip64Offset = locator.getLong(8);
                ByteBuffer z = readAt(zip64Offset, 56);
                if (z.getInt(0) != ZIP64_EOCD_SIG) {
                    throw new ArchiveException(ArchiveCodes.ZIP_CORRUPT, label + " bad zip64 record");
                }
                entries = z.getLong(32);
                cdSize = z.getLong(40);
                cdOffset = z.getLong(48);
            }
        }
        if (cdOffset < 0 || cdSize < 0 || cdOffset + cdSize > fileSize) {
            throw new ArchiveException(ArchiveCodes.ZIP_CORRUPT, label + " central directory out of range");
        }
        if (entries > limits.maxEntries()) {
            throw new ArchiveException(ArchiveCodes.ZIP_TOO_MANY_ENTRIES, label + " entries=" + entries);
        }
        return new Directory(cdOffset, cdSize, entries);
    }

    /** 중앙 디렉터리를 한 번 훑어 이름 색인을 만든다. 힙은 엔트리 수와 무관하다. */
    private List<String> scan(Directory directory, Path indexFile) throws IOException {
        List<String> shallow = new ArrayList<>();
        long totalDeclared = 0;
        long seen = 0;
        try (ExternalSortedIndex.Writer writer = new ExternalSortedIndex.Writer(indexFile, 8, 256 * 1024);
             InputStream raw = new BufferedInputStream(new ChannelSlice(directory.offset, directory.size), 256 * 1024)) {
            LittleEndianReader in = new LittleEndianReader(raw);
            long position = directory.offset;
            long end = directory.offset + directory.size;
            ByteBuffer payload = ByteBuffer.allocate(8);
            while (position < end) {
                Central cen = Central.read(in, position, label);
                if (cen == null) {
                    break;
                }
                seen++;
                if (seen > limits.maxEntries()) {
                    throw new ArchiveException(ArchiveCodes.ZIP_TOO_MANY_ENTRIES, label);
                }
                position += cen.recordLength;
                Decoded decoded = decodeName(cen);
                if (decoded.fallback) {
                    issue(ArchiveIssue.warning(ArchiveCodes.NAME_ENCODING, decoded.name));
                }
                String name = decoded.name;
                if (name.endsWith("/")) {
                    continue; // 디렉터리 엔트리
                }
                if (!ArchiveEntryNames.isSafe(name)) {
                    issue(ArchiveIssue.error(ArchiveCodes.ENTRY_NAME_REJECTED, sanitize(name)));
                    continue;
                }
                if (cen.isSymlink()) {
                    issue(ArchiveIssue.error(ArchiveCodes.ENTRY_NAME_REJECTED, "symlink:" + name));
                    continue;
                }
                totalDeclared += cen.size;
                if (totalDeclared > limits.maxTotalBytes() || totalDeclared < 0) {
                    throw new ArchiveException(ArchiveCodes.TOTAL_SIZE_EXCEEDED, label);
                }
                if (declaredBomb(cen.size, cen.compressedSize)) {
                    // 색인에는 넣는다 — 열 때 같은 판정으로 거부해, "없다"가 아니라 "폭탄"으로 보고되게.
                    issue(ArchiveIssue.error(ArchiveCodes.ENTRY_BOMB, name));
                }
                if (name.indexOf('/') == name.lastIndexOf('/') && shallow.size() < ROOT_CANDIDATE_LIMIT) {
                    shallow.add(name); // 루트 또는 한 단계 아래 — 내보내기 루트 판별용
                }
                payload.clear();
                payload.putLong(cen.headerOffset);
                writer.add(ArchiveEntryNames.hash(name), payload.array().clone());
            }
            writer.finish();
        }
        return shallow;
    }

    private boolean declaredBomb(long size, long compressed) {
        if (size <= limits.ratioFloorBytes()) {
            return false;
        }
        return compressed <= 0 || size / Math.max(1, compressed) > limits.maxCompressionRatio();
    }

    private void issue(ArchiveIssue issue) {
        if (issueCount.incrementAndGet() <= limits.maxIssues()) {
            issues.add(issue);
        }
    }

    private static String sanitize(String name) {
        StringBuilder sb = new StringBuilder(Math.min(name.length(), 200));
        for (int i = 0; i < name.length() && sb.length() < 200; i++) {
            char c = name.charAt(i);
            sb.append(c < 0x20 || c == 0x7f ? '?' : c);
        }
        return sb.toString();
    }

    private record Decoded(String name, boolean fallback) {
    }

    /** UTF-8 플래그 → Info-ZIP 유니코드 경로(0x7075) → 엄격 UTF-8 → CP437 순서로 이름을 읽는다. */
    private static Decoded decodeName(Central cen) {
        if ((cen.flags & FLAG_UTF8) != 0) {
            return new Decoded(new String(cen.name, StandardCharsets.UTF_8), false);
        }
        String unicodePath = cen.unicodePath();
        if (unicodePath != null) {
            return new Decoded(unicodePath, false);
        }
        CharsetDecoder strict = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer chars = strict.decode(ByteBuffer.wrap(cen.name));
            return new Decoded(chars.toString(), false);
        } catch (CharacterCodingException e) {
            boolean ascii = true;
            for (byte b : cen.name) {
                if (b < 0) {
                    ascii = false;
                    break;
                }
            }
            return new Decoded(new String(cen.name, CP437), !ascii);
        }
    }

    @Override
    public String label() {
        return label;
    }

    @Override
    public Optional<ArchiveEntry> find(String name) {
        if (!ArchiveEntryNames.isSafe(name)) {
            return Optional.empty();
        }
        List<byte[]> candidates = index.lookup(ArchiveEntryNames.hash(name));
        ArchiveEntry found = null;
        for (byte[] payload : candidates) {
            long headerOffset = ByteBuffer.wrap(payload).getLong();
            Central cen = readCentralAt(headerOffset);
            if (!decodeName(cen).name.equals(name)) {
                continue; // 해시 충돌
            }
            if (found != null) {
                // 같은 이름이 둘 — 어느 쪽이 맞는지 모른다. 앞(중앙 디렉터리 순서)을 쓰고 알린다.
                issue(ArchiveIssue.warning(ArchiveCodes.ENTRY_DUPLICATE, name));
                break;
            }
            found = new ArchiveEntry(name, cen.size, cen.compressedSize, cen.crc, headerOffset);
        }
        return Optional.ofNullable(found);
    }

    private Central readCentralAt(long headerOffset) {
        try {
            ByteBuffer fixed = readAt(headerOffset, CEN_FIXED);
            int nameLen = Short.toUnsignedInt(fixed.getShort(28));
            int extraLen = Short.toUnsignedInt(fixed.getShort(30));
            int commentLen = Short.toUnsignedInt(fixed.getShort(32));
            int total = CEN_FIXED + nameLen + extraLen + commentLen;
            ByteBuffer whole = readAt(headerOffset, total);
            byte[] bytes = new byte[total];
            whole.get(bytes);
            return Central.read(new LittleEndianReader(new java.io.ByteArrayInputStream(bytes)), headerOffset, label);
        } catch (IOException e) {
            throw ArchiveException.io(label, e);
        }
    }

    @Override
    public InputStream open(ArchiveEntry entry) {
        Central cen = readCentralAt(entry.handle());
        if ((cen.flags & FLAG_ENCRYPTED) != 0) {
            throw new ArchiveException(ArchiveCodes.ENTRY_ENCRYPTED, entry.name());
        }
        if (cen.method != METHOD_STORED && cen.method != METHOD_DEFLATED) {
            throw new ArchiveException(ArchiveCodes.ENTRY_METHOD_UNSUPPORTED, entry.name() + " method=" + cen.method);
        }
        if (cen.size > limits.maxEntryBytes()) {
            throw new ArchiveException(ArchiveCodes.ENTRY_TOO_LARGE, entry.name());
        }
        if (declaredBomb(cen.size, cen.compressedSize)) {
            throw new ArchiveException(ArchiveCodes.ENTRY_BOMB, entry.name());
        }
        try {
            ByteBuffer local = readAt(cen.localOffset, LOC_FIXED);
            if (local.getInt(0) != LOC_SIG) {
                throw new ArchiveException(ArchiveCodes.ZIP_CORRUPT, entry.name() + " bad local header");
            }
            long dataStart = cen.localOffset + LOC_FIXED
                    + Short.toUnsignedInt(local.getShort(26)) + Short.toUnsignedInt(local.getShort(28));
            if (dataStart + cen.compressedSize > channel.size()) {
                throw new ArchiveException(ArchiveCodes.ZIP_CORRUPT, entry.name() + " data out of range");
            }
            InputStream raw = new ChannelSlice(dataStart, cen.compressedSize);
            InputStream data = cen.method == METHOD_STORED
                    ? raw
                    : new InflaterInputStream(new DummyTailInputStream(raw), new Inflater(true), 64 * 1024) {
                        @Override
                        public void close() throws IOException {
                            super.close();
                            inf.end();
                        }
                    };
            return new GuardedInputStream(data, entry.name(), cen.size, cen.crc, limits.maxEntryBytes());
        } catch (IOException e) {
            throw ArchiveException.io(entry.name(), e);
        }
    }

    @Override
    public List<String> rootCandidates(String fileName) {
        List<String> out = new ArrayList<>();
        for (String name : shallowNames) {
            if (name.equals(fileName) || name.endsWith("/" + fileName)) {
                out.add(name);
            }
        }
        return out;
    }

    @Override
    public List<ArchiveIssue> scanIssues() {
        synchronized (issues) {
            return List.copyOf(issues);
        }
    }

    @Override
    public long scanIssueCount() {
        return issueCount.get();
    }

    @Override
    public void close() {
        try {
            index.close();
        } catch (IOException ignored) {
            // 읽기 전용 색인
        }
        try {
            channel.close();
        } catch (IOException ignored) {
            // 읽기 전용 채널
        }
    }

    private ByteBuffer readAt(long position, int len) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN);
        synchronized (channel) {
            channel.position(position);
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) {
                    throw new java.io.EOFException(label + " truncated at " + position);
                }
            }
        }
        return buffer.flip();
    }

    /** 채널의 [start, start+length) 구간 스트림. 채널 위치는 읽을 때마다 다시 잡는다(공유 채널). */
    private final class ChannelSlice extends InputStream {
        private long position;
        private final long end;

        ChannelSlice(long start, long length) {
            this.position = start;
            this.end = start + length;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (position >= end) {
                return -1;
            }
            int want = (int) Math.min(len, end - position);
            ByteBuffer buffer = ByteBuffer.wrap(b, off, want);
            int n;
            synchronized (channel) {
                channel.position(position);
                n = channel.read(buffer);
            }
            if (n < 0) {
                throw new java.io.EOFException(label + " truncated");
            }
            position += n;
            return n;
        }
    }

    /**
     * nowrap Inflater는 입력 끝에 더미 바이트 하나가 더 있어야 마지막 블록을 확정한다(JDK Inflater 문서).
     * JDK ZipFile도 같은 처리를 한다.
     */
    private static final class DummyTailInputStream extends InputStream {
        private final InputStream in;
        private boolean dummySent;

        DummyTailInputStream(InputStream in) {
            this.in = in;
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b < 0 && !dummySent) {
                dummySent = true;
                return 0;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n < 0 && !dummySent && len > 0) {
                dummySent = true;
                b[off] = 0;
                return 1;
            }
            return n;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    /** 선언 크기 초과(폭탄)·엔트리 상한·CRC를 읽는 동안 검사한다. */
    static final class GuardedInputStream extends InputStream {
        private final InputStream in;
        private final String name;
        private final long declared;
        private final long expectedCrc;
        private final long hardLimit;
        private final CRC32 crc = new CRC32();
        private long count;
        private boolean verified;

        GuardedInputStream(InputStream in, String name, long declared, long expectedCrc, long hardLimit) {
            this.in = in;
            this.name = name;
            this.declared = declared;
            this.expectedCrc = expectedCrc;
            this.hardLimit = hardLimit;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n < 0) {
                verify();
                return -1;
            }
            count += n;
            if (declared >= 0 && count > declared) {
                throw new ArchiveException(ArchiveCodes.ENTRY_BOMB, name + " exceeds declared size");
            }
            if (count > hardLimit) {
                throw new ArchiveException(ArchiveCodes.ENTRY_TOO_LARGE, name);
            }
            crc.update(b, off, n);
            return n;
        }

        private void verify() {
            if (verified) {
                return;
            }
            verified = true;
            if (declared >= 0 && count != declared) {
                throw new ArchiveException(ArchiveCodes.ZIP_CORRUPT, name + " shorter than declared");
            }
            if (expectedCrc >= 0 && crc.getValue() != expectedCrc) {
                throw new ArchiveException(ArchiveCodes.ENTRY_CRC_MISMATCH, name);
            }
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    /** 중앙 디렉터리 레코드 하나. */
    private static final class Central {
        int versionMadeBy;
        int flags;
        int method;
        long crc;
        long compressedSize;
        long size;
        long localOffset;
        long externalAttributes;
        byte[] name;
        byte[] extra;
        long headerOffset;
        long recordLength;

        static Central read(LittleEndianReader in, long headerOffset, String label) throws IOException {
            long sig = in.u32OrEof();
            if (sig < 0) {
                return null;
            }
            if (sig == EOCD_SIG || sig == ZIP64_EOCD_SIG) {
                return null;
            }
            if (sig != CEN_SIG) {
                throw new ArchiveException(ArchiveCodes.ZIP_CORRUPT, label + " bad central header at " + headerOffset);
            }
            Central c = new Central();
            c.headerOffset = headerOffset;
            c.versionMadeBy = in.u16();
            in.u16(); // version needed
            c.flags = in.u16();
            c.method = in.u16();
            in.u16(); // time
            in.u16(); // date
            c.crc = in.u32();
            c.compressedSize = in.u32();
            c.size = in.u32();
            int nameLen = in.u16();
            int extraLen = in.u16();
            int commentLen = in.u16();
            in.u16(); // disk start
            in.u16(); // internal attrs
            c.externalAttributes = in.u32();
            c.localOffset = in.u32();
            c.name = in.bytes(nameLen);
            c.extra = in.bytes(extraLen);
            in.skip(commentLen);
            c.recordLength = CEN_FIXED + (long) nameLen + extraLen + commentLen;
            c.applyZip64();
            return c;
        }

        /** ZIP64 확장 필드(0x0001): 0xFFFFFFFF로 표시된 값만 순서대로 들어 있다. */
        private void applyZip64() {
            ByteBuffer e = ByteBuffer.wrap(extra).order(ByteOrder.LITTLE_ENDIAN);
            while (e.remaining() >= 4) {
                int id = Short.toUnsignedInt(e.getShort());
                int len = Short.toUnsignedInt(e.getShort());
                if (len > e.remaining()) {
                    return;
                }
                int next = e.position() + len;
                if (id == 0x0001) {
                    if (size == 0xFFFFFFFFL && e.position() + 8 <= next) {
                        size = e.getLong();
                    }
                    if (compressedSize == 0xFFFFFFFFL && e.position() + 8 <= next) {
                        compressedSize = e.getLong();
                    }
                    if (localOffset == 0xFFFFFFFFL && e.position() + 8 <= next) {
                        localOffset = e.getLong();
                    }
                }
                e.position(next);
            }
        }

        /** Info-ZIP Unicode Path(0x7075): version(1) + crc(4) + UTF-8 이름. 원래 이름 CRC가 맞을 때만 쓴다. */
        String unicodePath() {
            ByteBuffer e = ByteBuffer.wrap(extra).order(ByteOrder.LITTLE_ENDIAN);
            while (e.remaining() >= 4) {
                int id = Short.toUnsignedInt(e.getShort());
                int len = Short.toUnsignedInt(e.getShort());
                if (len > e.remaining()) {
                    return null;
                }
                int next = e.position() + len;
                if (id == 0x7075 && len >= 5) {
                    e.get(); // version
                    long nameCrc = Integer.toUnsignedLong(e.getInt());
                    CRC32 check = new CRC32();
                    check.update(name);
                    if (check.getValue() != nameCrc) {
                        return null;
                    }
                    byte[] utf8 = new byte[len - 5];
                    e.get(utf8);
                    return new String(utf8, StandardCharsets.UTF_8);
                }
                e.position(next);
            }
            return null;
        }

        boolean isSymlink() {
            int host = versionMadeBy >>> 8;
            if (host != 3) { // UNIX
                return false;
            }
            long mode = (externalAttributes >>> 16) & 0xFFFF;
            return (mode & 0170000) == 0120000;
        }
    }

    /** 리틀 엔디언 정수 읽기. */
    private static final class LittleEndianReader {
        private final InputStream in;

        LittleEndianReader(InputStream in) {
            this.in = in;
        }

        int u8() throws IOException {
            int b = in.read();
            if (b < 0) {
                throw new java.io.EOFException("central directory truncated");
            }
            return b;
        }

        int u16() throws IOException {
            return u8() | (u8() << 8);
        }

        long u32() throws IOException {
            return (u16() & 0xFFFFL) | ((long) u16() << 16);
        }

        long u32OrEof() throws IOException {
            int first = in.read();
            if (first < 0) {
                return -1;
            }
            return (first | (u8() << 8) | ((long) u8() << 16) | ((long) u8() << 24)) & 0xFFFFFFFFL;
        }

        byte[] bytes(int len) throws IOException {
            byte[] out = in.readNBytes(len);
            if (out.length != len) {
                throw new java.io.EOFException("central directory truncated");
            }
            return out;
        }

        void skip(long n) throws IOException {
            long left = n;
            while (left > 0) {
                long s = in.skip(left);
                if (s <= 0) {
                    u8();
                    s = 1;
                }
                left -= s;
            }
        }
    }
}
