package com.platform.migrationservice.migration.confluence.archive;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.migration.confluence.archive.index.ArchiveObject;
import com.platform.migrationservice.migration.confluence.archive.index.EntitiesXmlScanner;
import com.platform.migrationservice.migration.confluence.archive.source.ArchiveEntry;
import com.platform.migrationservice.migration.confluence.archive.source.ArchiveEntryNames;
import com.platform.migrationservice.migration.confluence.archive.source.ArchiveSource;
import com.platform.migrationservice.migration.confluence.archive.source.ArchiveSourceResolver;
import com.platform.migrationservice.migration.confluence.archive.source.ZipArchiveSource;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

/** AC-4.3: XXE·경로 탐색·압축 폭탄·마운트 루트 밖 접근. */
class ArchiveSecurityTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tmp;

    // ── 엔트리 이름 ──

    @Test
    void 위험한_엔트리_이름을_거부한다() {
        for (String bad : List.of("../etc/passwd", "a/../../b", "/etc/passwd", "C:/Windows/x", "a\\..\\b",
                "a//b", "./a", "a/./b", "a\u0000b", "")) {
            assertThat(ArchiveEntryNames.isSafe(bad)).as(bad).isFalse();
        }
        for (String ok : List.of("entities.xml", "attachments/1/2/3", "폴더/파일 이름.png", "a..b/c")) {
            assertThat(ArchiveEntryNames.isSafe(ok)).as(ok).isTrue();
        }
    }

    @Test
    void 경로_탐색_엔트리는_색인에서_빠지고_이슈로_남는다() throws Exception {
        SyntheticConfluenceArchive.Options o = new SyntheticConfluenceArchive.Options();
        o.pages = 2;
        o.extraEntries = z -> {
            SyntheticConfluenceArchive.put(z, "../../etc/cron.d/evil", "x".getBytes());
            SyntheticConfluenceArchive.put(z, "/abs/evil", "x".getBytes());
            SyntheticConfluenceArchive.put(z, "attachments/..\\..\\evil", "x".getBytes());
        };
        Path mount = Files.createDirectories(tmp.resolve("mount"));
        SyntheticConfluenceArchive.write(mount.resolve("b.zip"), o);
        ArchiveSourceResolver resolver = new ArchiveSourceResolver(mount, ArchiveLimits.defaults(), null);
        try (ConfluenceArchiveReader reader = ConfluenceArchiveReader.open(resolver, "b.zip", tmp.resolve("w"),
                ArchiveLimits.defaults(), JSON, ZoneOffset.UTC)) {
            List<ArchiveIssue> issues = reader.scanIssues();
            assertThat(issues).filteredOn(i -> i.code().equals(ArchiveCodes.ENTRY_NAME_REJECTED)).hasSize(3);
            // 정상 데이터는 그대로 옮길 수 있다
            assertThat(reader.assemble(Long.toString(SyntheticConfluenceArchive.pageId(1)), 0, false)
                    .snapshot().at("/content/title").asText()).isEqualTo("Page 1");
        }
        assertThat(Files.exists(tmp.resolve("etc"))).isFalse();
    }

    // ── 마운트 루트 ──

    @Test
    void 마운트_루트_밖은_읽지_않는다() throws Exception {
        Path mount = Files.createDirectories(tmp.resolve("mount"));
        Files.writeString(tmp.resolve("secret.zip"), "x");
        ArchiveSourceResolver resolver = new ArchiveSourceResolver(mount, ArchiveLimits.defaults(), null);
        for (String bad : List.of("../secret.zip", "a/../../secret.zip", tmp.resolve("secret.zip").toString())) {
            assertThatThrownBy(() -> resolver.resolve(bad, tmp.resolve("w")))
                    .as(bad)
                    .isInstanceOf(ArchiveException.class)
                    .extracting("code").isEqualTo(ArchiveCodes.SOURCE_OUTSIDE_ROOT);
        }
        assertThatThrownBy(() -> resolver.resolve("s3://bucket/b.zip", tmp.resolve("w")))
                .isInstanceOf(ArchiveException.class)
                .extracting("code").isEqualTo(ArchiveCodes.SOURCE_UNSUPPORTED);
        assertThatThrownBy(() -> resolver.resolve("missing.zip", tmp.resolve("w")))
                .isInstanceOf(ArchiveException.class)
                .extracting("code").isEqualTo(ArchiveCodes.SOURCE_NOT_FOUND);
    }

    @Test
    void 심볼릭_링크로_루트를_빠져나가지_못한다() throws Exception {
        Path mount = Files.createDirectories(tmp.resolve("mount"));
        Path outside = Files.createDirectories(tmp.resolve("outside"));
        Files.writeString(outside.resolve("x.zip"), "x");
        Path link = mount.resolve("link");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (Exception e) {
            assumeThat(false).as("심볼릭 링크를 만들 권한이 없다(Windows 비관리자)").isTrue();
        }
        ArchiveSourceResolver resolver = new ArchiveSourceResolver(mount, ArchiveLimits.defaults(), null);
        assertThatThrownBy(() -> resolver.resolve("link/x.zip", tmp.resolve("w")))
                .isInstanceOf(ArchiveException.class)
                .extracting("code").isEqualTo(ArchiveCodes.SOURCE_OUTSIDE_ROOT);
    }

    // ── XXE ──

    @Test
    void DOCTYPE과_외부_엔터티를_거부한다() {
        String xxe = "<?xml version=\"1.0\"?><!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]>"
                + "<hibernate-generic><object class=\"Page\"><id name=\"id\">1</id>"
                + "<property name=\"title\">&e;</property></object></hibernate-generic>";
        EntitiesXmlScanner scanner = new EntitiesXmlScanner(1024, (c, i, p) -> { });
        assertThatThrownBy(() -> scanner.scan(new ByteArrayInputStream(xxe.getBytes()), o -> { }))
                .isInstanceOf(ArchiveException.class)
                .extracting("code").isEqualTo(ArchiveCodes.XML_DOCTYPE_REJECTED);

        String bomb = "<?xml version=\"1.0\"?><!DOCTYPE x [<!ENTITY a \"aaaa\"><!ENTITY b \"&a;&a;&a;\">]>"
                + "<hibernate-generic><object class=\"Page\"><id name=\"id\">1</id>"
                + "<property name=\"title\">&b;</property></object></hibernate-generic>";
        assertThatThrownBy(() -> scanner.scan(new ByteArrayInputStream(bomb.getBytes()), o -> { }))
                .isInstanceOf(ArchiveException.class)
                .extracting("code").isEqualTo(ArchiveCodes.XML_DOCTYPE_REJECTED);
    }

    @Test
    void XXE가_든_아카이브는_색인_전에_멈춘다() throws Exception {
        SyntheticConfluenceArchive.Options o = new SyntheticConfluenceArchive.Options();
        o.pages = 1;
        o.rawPrologue = "<?xml version=\"1.0\"?><!DOCTYPE hibernate-generic [<!ENTITY xxe SYSTEM \"file:///etc/hosts\">]>";
        Path mount = Files.createDirectories(tmp.resolve("mount"));
        SyntheticConfluenceArchive.write(mount.resolve("x.zip"), o);
        ArchiveSourceResolver resolver = new ArchiveSourceResolver(mount, ArchiveLimits.defaults(), null);
        assertThatThrownBy(() -> ConfluenceArchiveReader.open(resolver, "x.zip", tmp.resolve("w"),
                ArchiveLimits.defaults(), JSON, ZoneOffset.UTC))
                .isInstanceOf(ArchiveException.class)
                .extracting("code").isEqualTo(ArchiveCodes.XML_DOCTYPE_REJECTED);
    }

    @Test
    void 스캐너는_참조와_텍스트를_가르고_컬렉션을_건너뛰며_큰_값은_버린다() {
        String xml = "<hibernate-generic><object class=\"Page\" package=\"p\"><id name=\"id\">5</id>"
                + "<property name=\"title\"><![CDATA[제목 <b>]]></property>"
                + "<property name=\"space\" class=\"Space\" package=\"s\"><id name=\"id\">9</id></property>"
                + "<collection name=\"children\"><element class=\"Page\"><id name=\"id\">6</id></element></collection>"
                + "<property name=\"empty\"/>"
                + "<property name=\"big\">" + "x".repeat(200) + "</property>"
                + "</object></hibernate-generic>";
        List<ArchiveObject> out = new ArrayList<>();
        List<String> oversize = new ArrayList<>();
        new EntitiesXmlScanner(100, (c, i, p) -> oversize.add(c + ":" + i + ":" + p))
                .scan(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)), out::add);
        assertThat(out).hasSize(1);
        ArchiveObject page = out.get(0);
        assertThat(page.id()).isEqualTo("5");
        assertThat(page.text("title")).isEqualTo("제목 <b>");
        assertThat(page.refId("space")).contains("9");
        assertThat(page.refClass("space")).isEqualTo("Space");
        assertThat(page.text("empty")).isEmpty();
        assertThat(page.properties()).doesNotContainKey("children").doesNotContainKey("big");
        assertThat(oversize).containsExactly("Page:5:big");
    }

    // ── zip 폭탄·손상 ──

    @Test
    void 선언_비율_폭탄은_열_때_거부한다() throws Exception {
        Path zip = tmp.resolve("bomb.zip");
        ArchiveLimits limits = new ArchiveLimits(1000, 1L << 40, 100, 1024, 1L << 40, 1 << 20, 100);
        try (var z = new org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(zip.toFile())) {
            z.putArchiveEntry(new ZipArchiveEntry("zeros.bin"));
            z.write(new byte[4 * 1024 * 1024]); // 4MB 0 → 수 KB로 압축(비율 > 100)
            z.closeArchiveEntry();
        }
        try (ArchiveSource source = new ZipArchiveSource(FileChannel.open(zip), "bomb", tmp.resolve("w"), limits)) {
            assertThat(source.scanIssues()).extracting(ArchiveIssue::code).contains(ArchiveCodes.ENTRY_BOMB);
            ArchiveEntry entry = source.find("zeros.bin").orElseThrow();
            assertThatThrownBy(() -> source.open(entry))
                    .isInstanceOf(ArchiveException.class)
                    .extracting("code").isEqualTo(ArchiveCodes.ENTRY_BOMB);
        }
    }

    @Test
    void 선언_크기를_속인_엔트리는_넘는_순간_멈추고_CRC_불일치도_잡는다() throws Exception {
        byte[] payload = "hello archive world, hello archive world".getBytes();
        Path zip = tmp.resolve("lie.zip");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(zip))) {
            z.putNextEntry(new java.util.zip.ZipEntry("lie.txt"));
            z.write(payload);
            z.closeEntry();
            z.putNextEntry(new java.util.zip.ZipEntry("crc.txt"));
            z.write(payload);
            z.closeEntry();
            z.putNextEntry(new java.util.zip.ZipEntry("enc.txt"));
            z.write(payload);
            z.closeEntry();
        }
        patchCentral(zip, "lie.txt", 24, 5);           // 풀린 크기 → 5
        patchCentral(zip, "crc.txt", 16, 0x12345678);  // CRC
        patchCentralShort(zip, "enc.txt", 8, 0x0001 | 0x0008); // 암호화 플래그
        try (ArchiveSource source = new ZipArchiveSource(FileChannel.open(zip), "lie", tmp.resolve("w"),
                ArchiveLimits.defaults())) {
            try (InputStream in = source.open(source.find("lie.txt").orElseThrow())) {
                assertThatThrownBy(in::readAllBytes)
                        .isInstanceOf(ArchiveException.class)
                        .extracting("code").isEqualTo(ArchiveCodes.ENTRY_BOMB);
            }
            try (InputStream in = source.open(source.find("crc.txt").orElseThrow())) {
                assertThatThrownBy(in::readAllBytes)
                        .isInstanceOf(ArchiveException.class)
                        .extracting("code").isEqualTo(ArchiveCodes.ENTRY_CRC_MISMATCH);
            }
            assertThatThrownBy(() -> source.open(source.find("enc.txt").orElseThrow()))
                    .isInstanceOf(ArchiveException.class)
                    .extracting("code").isEqualTo(ArchiveCodes.ENTRY_ENCRYPTED);
        }
    }

    @Test
    void 손상된_zip을_열다_실패하면_파일_핸들을_닫는다() throws Exception {
        Path mount = Files.createDirectories(tmp.resolve("mount"));
        Path broken = mount.resolve("broken.zip");
        Files.write(broken, new byte[]{'P', 'K', 3, 4, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0});
        ArchiveSourceResolver resolver = new ArchiveSourceResolver(mount, ArchiveLimits.defaults(), null);
        assertThatThrownBy(() -> resolver.resolve("broken.zip", tmp.resolve("w")))
                .isInstanceOf(ArchiveException.class)
                .extracting("code").isEqualTo(ArchiveCodes.ZIP_CORRUPT);
        // Windows는 열린 파일을 지우지 못한다 — 채널이 닫혔으면 지워진다
        Files.delete(broken);
        assertThat(Files.exists(broken)).isFalse();
    }

    @Test
    void 엔트리_수_상한을_넘는_zip은_시작_전에_거부한다() throws Exception {
        Path zip = tmp.resolve("many.zip");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (int i = 0; i < 20; i++) {
                z.putNextEntry(new java.util.zip.ZipEntry("f" + i));
                z.closeEntry();
            }
        }
        ArchiveLimits limits = new ArchiveLimits(10, 1L << 30, 1000, 1 << 20, 1L << 40, 1 << 20, 100);
        assertThatThrownBy(() -> new ZipArchiveSource(FileChannel.open(zip), "many", tmp.resolve("w"), limits))
                .isInstanceOf(ArchiveException.class)
                .extracting("code").isEqualTo(ArchiveCodes.ZIP_TOO_MANY_ENTRIES);
    }

    /** 중앙 디렉터리에서 이름이 name인 레코드의 offset 위치 4바이트를 바꾼다. */
    private static void patchCentral(Path zip, String name, int offset, int value) throws Exception {
        patch(zip, name, offset, 4, value);
    }

    private static void patchCentralShort(Path zip, String name, int offset, int value) throws Exception {
        patch(zip, name, offset, 2, value);
    }

    private static void patch(Path zip, String name, int offset, int width, int value) throws Exception {
        byte[] bytes = Files.readAllBytes(zip);
        ByteBuffer b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i + 46 < bytes.length; i++) {
            if (b.getInt(i) == 0x02014b50 && Short.toUnsignedInt(b.getShort(i + 28)) == nameBytes.length) {
                boolean match = true;
                for (int k = 0; k < nameBytes.length; k++) {
                    if (bytes[i + 46 + k] != nameBytes[k]) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    if (width == 4) {
                        b.putInt(i + offset, value);
                    } else {
                        b.putShort(i + offset, (short) value);
                    }
                    try (FileChannel ch = FileChannel.open(zip, StandardOpenOption.WRITE)) {
                        ch.write(ByteBuffer.wrap(bytes));
                    }
                    return;
                }
            }
        }
        throw new IllegalStateException("central record not found: " + name);
    }
}
