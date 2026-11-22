package com.platform.migrationservice.migration.notion.export;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NotionExportArchiveTest {

    @TempDir
    Path temp;

    private final NotionExportScanner scanner = new NotionExportScanner();

    @Test
    void 여러_파트에_흩어진_트리를_하나로_합치고_부모를_붙인다() throws Exception {
        SyntheticNotionExport.Expected expected = SyntheticNotionExport.seed(7).pages(60).fanout(3)
                .databases(2).rowsPerDatabase(4).attachmentsPerPage(1).parts(3).write(temp);

        try (NotionExportArchive archive = open(expected.partFiles())) {
            InMemoryNotionExportIndex index = new InMemoryNotionExportIndex();
            NotionExportScanSummary summary = scanner.scan(archive, index);

            assertThat(summary.parts()).isEqualTo(3);
            assertThat(summary.pages()).isEqualTo(expected.pageCount());
            assertThat(summary.assets()).isEqualTo(expected.assetCount());
            assertThat(summary.sitemapPresent()).isTrue();
            assertThat(summary.issues()).isEmpty();

            Map<String, NotionExportPageRef> seen = new HashMap<>();
            scanner.forEachPage(archive, index, ref -> seen.put(ref.path(), ref));
            assertThat(seen).hasSize(expected.pages().size());
            expected.pages().forEach((path, idAndParent) -> {
                NotionExportPageRef ref = seen.get(Normalizer.normalize(path, Normalizer.Form.NFC));
                assertThat(ref).as(path).isNotNull();
                assertThat(ref.pageId()).isEqualTo(idAndParent[0]);
                assertThat(ref.parentId()).as("parent of " + path).isEqualTo(idAndParent[1]);
                assertThat(ref.syntheticId()).isFalse();
            });
            // 첨부는 펼치지 않고 좌표로 다시 열어 바이트가 같다
            for (Map.Entry<String, String> asset : expected.assets().entrySet()) {
                ZipEntryLocator locator = index.asset(asset.getKey()).orElseThrow();
                try (InputStream input = archive.open(locator)) {
                    assertThat(SyntheticNotionExport.sha256(input.readAllBytes())).isEqualTo(asset.getValue());
                }
                assertThat(ZipEntryLocator.parse(locator.toLocatorString())).isEqualTo(locator);
            }
        }
    }

    @Test
    void 최상위_감싸는_폴더가_있어도_계층이_같다() throws Exception {
        SyntheticNotionExport.Expected expected = SyntheticNotionExport.seed(11).pages(15).fanout(2)
                .databases(1).parts(2).rootFolder("Export-1234").deflate(false).write(temp);
        try (NotionExportArchive archive = open(expected.partFiles())) {
            InMemoryNotionExportIndex index = new InMemoryNotionExportIndex();
            NotionExportScanSummary summary = scanner.scan(archive, index);
            assertThat(summary.sitemapPresent()).isTrue();
            List<NotionExportPageRef> refs = new ArrayList<>();
            scanner.forEachPage(archive, index, refs::add);
            assertThat(refs).hasSize((int) expected.pageCount());
            for (NotionExportPageRef ref : refs) {
                assertThat(ref.parentId()).isEqualTo(expected.pages().get(ref.path())[1]);
            }
        }
    }

    @Test
    void Markdown_CSV_내보내기는_HTML로_다시_내보내라는_오류로_거부한다() throws Exception {
        Path file = SyntheticNotionExport.zip(temp.resolve("md.zip"), zip -> {
            put(zip, "Workspace/문서 0123456789abcdef0123456789abcdef.md", "# 문서");
            put(zip, "Workspace/작업 0123456789abcdef0123456789abcde0.csv", "Name,Status");
            put(zip, "Workspace/작업 0123456789abcdef0123456789abcde0_all.csv", "Name,Status");
        });
        try (NotionExportArchive archive = open(List.of(file))) {
            assertThatThrownBy(() -> scanner.scan(archive, new InMemoryNotionExportIndex()))
                    .isInstanceOf(NotionExportException.class)
                    .hasMessageContaining("HTML로 다시 내보내")
                    .extracting(error -> ((NotionExportException) error).code())
                    .isEqualTo(NotionExportErrorCode.UNSUPPORTED_EXPORT_FORMAT);
        }
    }

    @Test
    void 바깥_zip_안에_파트_zip이_들어있으면_풀어서_지정하라고_거부한다() throws Exception {
        Path file = SyntheticNotionExport.zip(temp.resolve("outer.zip"), zip -> {
            put(zip, "Export-abc-Part-1.zip", "PK...");
            put(zip, "Export-abc-Part-2.zip", "PK...");
        });
        try (NotionExportArchive archive = open(List.of(file))) {
            assertThatThrownBy(() -> scanner.scan(archive, new InMemoryNotionExportIndex()))
                    .extracting(error -> ((NotionExportException) error).code())
                    .isEqualTo(NotionExportErrorCode.NESTED_ARCHIVE);
        }
    }

    @Test
    void 루트_밖을_가리키는_엔트리_이름은_아카이브째_거부한다() throws Exception {
        Path file = SyntheticNotionExport.zip(temp.resolve("evil.zip"), zip -> {
            put(zip, "ok 0123456789abcdef0123456789abcdef.html", "<article></article>");
            put(zip, "../../etc/passwd", "x");
        });
        try (NotionExportArchive archive = open(List.of(file))) {
            assertThatThrownBy(() -> scanner.scan(archive, new InMemoryNotionExportIndex()))
                    .extracting(error -> ((NotionExportException) error).code())
                    .isEqualTo(NotionExportErrorCode.ARCHIVE_UNSAFE_PATH);
        }
        assertThatThrownBy(() -> NotionExportPaths.normalizeEntryName("/abs/x.html"))
                .isInstanceOf(NotionExportException.class);
        assertThatThrownBy(() -> NotionExportPaths.normalizeEntryName("C:\\x.html"))
                .isInstanceOf(NotionExportException.class);
    }

    @Test
    void CRC가_틀린_엔트리는_끝까지_읽는_순간_손상으로_끊긴다() throws Exception {
        byte[] body = "첨부 본문 0123456789".getBytes(StandardCharsets.UTF_8);
        Path file = SyntheticNotionExport.zip(temp.resolve("crc.zip"), zip -> {
            put(zip, "p 0123456789abcdef0123456789abcdef.html", "<article></article>");
            putStored(zip, "p 0123456789abcdef0123456789abcdef/a.bin", body);
        });
        flipByteAfter(file, body);
        try (NotionExportArchive archive = open(List.of(file))) {
            InMemoryNotionExportIndex index = new InMemoryNotionExportIndex();
            scanner.scan(archive, index);
            ZipEntryLocator locator = index.asset("p 0123456789abcdef0123456789abcdef/a.bin").orElseThrow();
            assertThatThrownBy(() -> {
                try (InputStream input = archive.open(locator)) {
                    input.readAllBytes();
                }
            }).isInstanceOf(IOException.class)
                    .hasRootCauseInstanceOf(NotionExportException.class)
                    .rootCause().extracting(error -> ((NotionExportException) error).code())
                    .isEqualTo(NotionExportErrorCode.ARCHIVE_CORRUPT);
        }
    }

    @Test
    void 선언_크기를_속인_엔트리는_선언을_넘는_순간_끊긴다() throws Exception {
        byte[] zeros = new byte[1024 * 1024];
        Path file = SyntheticNotionExport.zip(temp.resolve("bomb.zip"), zip -> {
            put(zip, "p 0123456789abcdef0123456789abcdef.html", "<article></article>");
            try {
                zip.putNextEntry(new ZipEntry("p 0123456789abcdef0123456789abcdef/zeros.bin"));
                zip.write(zeros);
                zip.closeEntry();
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
        });
        patchDeclaredSize(file, "p 0123456789abcdef0123456789abcdef/zeros.bin", 1000);
        try (NotionExportArchive archive = open(List.of(file))) {
            InMemoryNotionExportIndex index = new InMemoryNotionExportIndex();
            scanner.scan(archive, index);
            ZipEntryLocator locator = index.asset("p 0123456789abcdef0123456789abcdef/zeros.bin").orElseThrow();
            assertThat(locator.size()).isEqualTo(1000);
            assertThatThrownBy(() -> {
                try (InputStream input = archive.open(locator)) {
                    input.readAllBytes();
                }
            }).rootCause().extracting(error -> ((NotionExportException) error).code())
                    .isEqualTo(NotionExportErrorCode.ARCHIVE_LIMIT_EXCEEDED);
        }
        // 압축률 가드 — 1MiB 0바이트는 수백 배로 압축된다
        NotionExportLimits strict = new NotionExportLimits(1000, 1L << 40, 1L << 40, 50, 0, 4096, 1 << 20);
        Path honest = SyntheticNotionExport.zip(temp.resolve("ratio.zip"), zip -> {
            try {
                zip.putNextEntry(new ZipEntry("zeros.bin"));
                zip.write(zeros);
                zip.closeEntry();
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
        });
        try (NotionExportArchive archive = NotionExportArchive.open(
                List.of(new NotionExportPart(1, ArchiveSource.ofFile(honest), null, null)), strict)) {
            assertThatThrownBy(() -> scanner.scan(archive, new InMemoryNotionExportIndex()))
                    .extracting(error -> ((NotionExportException) error).code())
                    .isEqualTo(NotionExportErrorCode.ARCHIVE_LIMIT_EXCEEDED);
        }
    }

    @Test
    void 매니페스트와_크기가_다르거나_순번이_비면_열지_않는다() throws Exception {
        SyntheticNotionExport.Expected expected = SyntheticNotionExport.seed(3).pages(3).parts(2).write(temp);
        Path first = expected.partFiles().get(0);
        assertThatThrownBy(() -> NotionExportArchive.open(List.of(
                new NotionExportPart(1, ArchiveSource.ofFile(first), Files.size(first) + 1, null)),
                NotionExportLimits.defaults()))
                .extracting(error -> ((NotionExportException) error).code())
                .isEqualTo(NotionExportErrorCode.PART_MISMATCH);
        assertThatThrownBy(() -> NotionExportArchive.open(List.of(
                new NotionExportPart(2, ArchiveSource.ofFile(first), null, null)), NotionExportLimits.defaults()))
                .extracting(error -> ((NotionExportException) error).code())
                .isEqualTo(NotionExportErrorCode.PART_MISMATCH);
        try (NotionExportArchive archive = NotionExportArchive.open(List.of(
                new NotionExportPart(1, ArchiveSource.ofFile(first), null, "0".repeat(64))), NotionExportLimits.defaults())) {
            assertThatThrownBy(archive::verifyChecksums)
                    .extracting(error -> ((NotionExportException) error).code())
                    .isEqualTo(NotionExportErrorCode.PART_MISMATCH);
        }
    }

    @Test
    void UTF8_플래그_없는_CP437_이름은_폴백하고_이슈를_남긴다() throws Exception {
        Path file = temp.resolve("cp437.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file), Charset.forName("IBM437"))) {
            put(zip, "café 0123456789abcdef0123456789abcdef.html", "<article></article>");
        }
        try (NotionExportArchive archive = open(List.of(file))) {
            InMemoryNotionExportIndex index = new InMemoryNotionExportIndex();
            NotionExportScanSummary summary = scanner.scan(archive, index);
            assertThat(summary.issues()).extracting(issue -> issue.code()).containsExactly("ARCHIVE_NAME_ENCODING");
            assertThat(index.page("café 0123456789abcdef0123456789abcdef.html")).isPresent();
        }
    }

    @Test
    void 파일명에_id가_없으면_경로로_합성_id를_만들고_이슈를_남긴다() throws Exception {
        Path file = SyntheticNotionExport.zip(temp.resolve("noid.zip"), zip -> {
            put(zip, "회의록.html", "<article id=\"aaaaaaaa-0000-4000-8000-000000000001\"></article>");
            put(zip, "회의록/첨부.png", "png");
        });
        try (NotionExportArchive archive = open(List.of(file))) {
            InMemoryNotionExportIndex index = new InMemoryNotionExportIndex();
            NotionExportScanSummary summary = scanner.scan(archive, index);
            assertThat(summary.issues()).extracting(issue -> issue.code()).contains("NOTION_EXPORT_ID_MISSING");
            NotionExportIndex.PageEntry entry = index.page("회의록.html").orElseThrow();
            assertThat(entry.syntheticId()).isTrue();
            assertThat(NotionExportScanner.pageKey("회의록.html").id()).isEqualTo(entry.pageId());
        }
    }

    @Test
    void 상대_링크는_NFC_정본_경로로_해석되고_루트_위로는_못_나간다() {
        String nfd = Normalizer.normalize("한글 문서 0123456789abcdef0123456789abcdef.html", Normalizer.Form.NFD);
        String encoded = java.net.URLEncoder.encode(nfd, StandardCharsets.UTF_8).replace("+", "%20");
        assertThat(NotionExportPaths.resolveRelative("상위 aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/페이지.html", "../" + encoded))
                .contains("한글 문서 0123456789abcdef0123456789abcdef.html");
        assertThat(NotionExportPaths.resolveRelative("페이지.html", "../../x.html")).isEmpty();
        assertThat(NotionExportPaths.resolveRelative("페이지.html", "https://example.com/x.html")).isEmpty();
        assertThat(NotionExportPaths.resolveRelative("페이지.html", "#heading")).isEmpty();
        assertThat(NotionExportPaths.resolveRelative("a/b.html", "c%2Bd.png?x=1#y")).contains("a/c+d.png");
        assertThat(NotionExportIds.fromName("문서 0123456789ABCDEF0123456789abcdef.html"))
                .contains("01234567-89ab-cdef-0123-456789abcdef");
        assertThat(NotionExportIds.titleFromName("문서 0123456789abcdef0123456789abcdef.html")).isEqualTo("문서");
    }

    /* ── 도구 ─────────────────────────────────────────────── */

    static NotionExportArchive open(List<Path> files) throws IOException {
        List<NotionExportPart> parts = new ArrayList<>();
        for (int index = 0; index < files.size(); index++) {
            Path file = files.get(index);
            parts.add(new NotionExportPart(index + 1, ArchiveSource.ofFile(file), Files.size(file), null));
        }
        return NotionExportArchive.open(parts, NotionExportLimits.defaults());
    }

    static void put(ZipOutputStream zip, String name, String body) {
        try {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(body.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private static void putStored(ZipOutputStream zip, String name, byte[] body) {
        try {
            ZipEntry entry = new ZipEntry(name);
            CRC32 crc = new CRC32();
            crc.update(body);
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(body.length);
            entry.setCompressedSize(body.length);
            entry.setCrc(crc.getValue());
            zip.putNextEntry(entry);
            zip.write(body);
            zip.closeEntry();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    /** STORED 본문의 첫 바이트를 뒤집는다(CRC 불일치). */
    private static void flipByteAfter(Path file, byte[] body) throws IOException {
        byte[] all = Files.readAllBytes(file);
        int at = indexOf(all, body);
        all[at] ^= 0x01;
        Files.write(file, all);
    }

    /** 중앙 디렉터리의 선언 압축 해제 크기를 거짓으로 바꾼다(폭탄 흉내). */
    private static void patchDeclaredSize(Path file, String name, int size) throws IOException {
        byte[] all = Files.readAllBytes(file);
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        for (int index = 0; index + 46 < all.length; index++) {
            if (all[index] == 0x50 && all[index + 1] == 0x4b && all[index + 2] == 0x01 && all[index + 3] == 0x02) {
                int nameLength = (all[index + 28] & 0xFF) | (all[index + 29] & 0xFF) << 8;
                if (nameLength == nameBytes.length && indexOf(slice(all, index + 46, nameLength), nameBytes) == 0) {
                    try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
                        raf.seek(index + 24);
                        raf.write(new byte[]{(byte) size, (byte) (size >> 8), (byte) (size >> 16), (byte) (size >> 24)});
                    }
                    return;
                }
            }
        }
        throw new IllegalStateException("central header not found");
    }

    private static byte[] slice(byte[] all, int from, int length) {
        byte[] out = new byte[length];
        System.arraycopy(all, from, out, 0, length);
        return out;
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int index = 0; index + needle.length <= haystack.length; index++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[index + j] != needle[j]) {
                    continue outer;
                }
            }
            return index;
        }
        throw new IllegalStateException("not found");
    }
}
