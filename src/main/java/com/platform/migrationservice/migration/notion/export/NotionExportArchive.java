package com.platform.migrationservice.migration.notion.export;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

import static com.platform.migrationservice.migration.notion.export.NotionExportErrorCode.PART_MISMATCH;

/**
 * 여러 파트 zip을 하나의 가상 트리로 본다. 파트마다 중앙 디렉터리만 읽고 펼치지 않는다.
 *
 * <p>엔트리 경로는 파트를 가로질러 한 이름공간이다 — 폴더가 파트 경계에 걸쳐도(앞 파트에 페이지 HTML,
 * 뒤 파트에 그 첨부) 같은 트리로 합쳐진다. 같은 경로가 두 파트에 있으면 앞 순번이 이긴다(색인이 판정).</p>
 */
public final class NotionExportArchive implements NotionArchive {

    private final List<NotionExportPart> parts;
    private final List<ZipPartReader> readers;
    private final NotionExportLimits limits;

    private NotionExportArchive(List<NotionExportPart> parts, List<ZipPartReader> readers, NotionExportLimits limits) {
        this.parts = parts;
        this.readers = readers;
        this.limits = limits;
    }

    public static NotionExportArchive open(List<NotionExportPart> parts, NotionExportLimits limits) throws IOException {
        if (parts == null || parts.isEmpty()) {
            throw new IllegalArgumentException("at least one part is required");
        }
        List<NotionExportPart> sorted = new ArrayList<>(parts);
        sorted.sort(Comparator.comparingInt(NotionExportPart::ordinal));
        for (int index = 0; index < sorted.size(); index++) {
            if (sorted.get(index).ordinal() != index + 1) {
                throw new NotionExportException(PART_MISMATCH, "part ordinals must be 1..n without gaps");
            }
        }
        List<ZipPartReader> readers = new ArrayList<>();
        for (NotionExportPart part : sorted) {
            long actual = part.source().size();
            if (part.expectedSize() != null && part.expectedSize() != actual) {
                throw new NotionExportException(PART_MISMATCH,
                        "part " + part.ordinal() + " size " + actual + " != manifest " + part.expectedSize());
            }
            readers.add(new ZipPartReader(part.ordinal(), part.source(), limits));
        }
        return new NotionExportArchive(List.copyOf(sorted), List.copyOf(readers), limits);
    }

    public NotionExportLimits limits() {
        return limits;
    }

    public int partCount() {
        return readers.size();
    }

    /** 전 파트의 엔트리를 순번 순서로 훑는다. 경로는 아직 정규화 전 원문 이름이다. */
    public void forEachEntry(Consumer<ZipPartReader.CentralEntry> consumer) throws IOException {
        for (ZipPartReader reader : readers) {
            reader.forEachEntry(consumer);
        }
    }

    public InputStream open(ZipEntryLocator locator) throws IOException {
        if (locator.part() < 1 || locator.part() > readers.size()) {
            throw new IllegalArgumentException("unknown part " + locator.part());
        }
        return readers.get(locator.part() - 1).open(locator);
    }

    @Override
    public String entryName(ZipEntryLocator locator) throws IOException {
        if (locator.part() < 1 || locator.part() > readers.size()) {
            throw new IllegalArgumentException("unknown part " + locator.part());
        }
        return readers.get(locator.part() - 1).localName(locator);
    }

    /** 매니페스트 sha256 대조(선택). 파트 전체를 한 번 순차로 읽는다. */
    @Override
    public void verifyChecksums() throws IOException {
        verifyChecksums(() -> { });
    }

    @Override
    public void verifyChecksums(Runnable progress) throws IOException {
        for (NotionExportPart part : parts) {
            if (part.expectedSha256() == null) {
                continue;
            }
            MessageDigest digest;
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException exception) {
                throw new IllegalStateException(exception);
            }
            ByteBuffer buffer = ByteBuffer.allocate(1024 * 1024);
            long position = 0;
            long size = part.source().size();
            while (position < size) {
                buffer.clear();
                int read = part.source().read(buffer, position);
                if (read < 0) {
                    break;
                }
                buffer.flip();
                digest.update(buffer);
                position += read;
                progress.run();
            }
            String actual = HexFormat.of().formatHex(digest.digest());
            if (!actual.equals(part.expectedSha256().toLowerCase(Locale.ROOT))) {
                throw new NotionExportException(PART_MISMATCH, "part " + part.ordinal() + " sha256 mismatch");
            }
        }
    }

    @Override
    public void close() throws IOException {
        IOException first = null;
        for (NotionExportPart part : parts) {
            try {
                part.source().close();
            } catch (IOException exception) {
                if (first == null) {
                    first = exception;
                }
            }
        }
        if (first != null) {
            throw first;
        }
    }
}
