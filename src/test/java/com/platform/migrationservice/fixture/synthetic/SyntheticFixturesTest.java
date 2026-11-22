package com.platform.migrationservice.fixture.synthetic;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;

/** W0 AC-0.1 — 생성형 픽스처는 같은 시드에서 바이트 단위로 같고, 디스크에 풀지 않고 만들어진다. */
class SyntheticFixturesTest {

    @TempDir Path dir;

    @Test
    void 같은_시드의_바이트_스트림은_같고_임의_오프셋부터_읽어도_이어진다() throws Exception {
        long size = 3 * SyntheticBytes.BLOCK + 123;
        String full = SyntheticBytes.sha256(42, size);
        assertThat(SyntheticBytes.sha256(42, size)).isEqualTo(full);
        assertThat(SyntheticBytes.sha256(43, size)).isNotEqualTo(full);

        byte[] whole;
        try (InputStream in = new SyntheticBytes(42, size)) {
            whole = in.readAllBytes();
        }
        long offset = SyntheticBytes.BLOCK + 777;
        byte[] tail;
        try (InputStream in = new SyntheticBytes(42, size, offset)) {
            tail = in.readAllBytes();
        }
        assertThat(tail).isEqualTo(java.util.Arrays.copyOfRange(whole, (int) offset, whole.length));
    }

    @Test
    void 컨플루언스_합성_아카이브는_같은_시드에서_바이트_단위로_같다() throws Exception {
        Path a = dir.resolve("a.zip");
        Path b = dir.resolve("b.zip");
        SyntheticConfluenceArchive.Summary summary = SyntheticConfluenceArchive.write(a,
                SyntheticConfluenceArchive.Spec.small(7));
        SyntheticConfluenceArchive.write(b, SyntheticConfluenceArchive.Spec.small(7));

        assertThat(SyntheticBytes.sha256(a)).isEqualTo(SyntheticBytes.sha256(b));
        assertThat(summary.pages()).isEqualTo(20);
        assertThat(summary.bodyVersions()).isEqualTo(20 * 3);
        try (ZipFile zip = new ZipFile(a.toFile())) {
            List<String> names = new ArrayList<>();
            zip.stream().map(ZipEntry::getName).forEach(names::add);
            assertThat(names).startsWith("exportDescriptor.properties", "entities.xml");
            assertThat(names.stream().filter(n -> n.startsWith("attachments/"))).hasSize(summary.attachments());
            long bytes = zip.stream().filter(e -> e.getName().startsWith("attachments/")).mapToLong(ZipEntry::getSize).sum();
            assertThat(bytes).isEqualTo(summary.attachmentBytes());
            String entities = new String(zip.getInputStream(zip.getEntry("entities.xml")).readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            assertThat(entities).contains("<object class=\"Page\"", "<object class=\"BodyContent\"",
                    "<object class=\"Attachment\"", "<object class=\"Comment\"", "originalVersion");
        }
    }

    @Test
    void 노션_합성_내보내기는_여러_파트로_나뉘고_같은_시드에서_같다() throws Exception {
        SyntheticNotionExport.Summary first = SyntheticNotionExport.write(dir.resolve("x"),
                SyntheticNotionExport.Spec.small(5));
        SyntheticNotionExport.Summary second = SyntheticNotionExport.write(dir.resolve("y"),
                SyntheticNotionExport.Spec.small(5));

        assertThat(first.parts()).hasSize(3);
        for (int i = 0; i < first.parts().size(); i++) {
            assertThat(SyntheticBytes.sha256(first.parts().get(i)))
                    .isEqualTo(SyntheticBytes.sha256(second.parts().get(i)));
        }
        try (ZipFile part1 = new ZipFile(first.parts().get(0).toFile())) {
            assertThat(part1.stream().map(ZipEntry::getName)).anyMatch(n -> n.endsWith("/index.html"));
        }
    }

    @Test
    void 스파스_파일은_크기만_잡고_내용은_0이다() throws Exception {
        Path file = SparseFiles.create(dir.resolve("sparse.bin"), 8L * 1024 * 1024);
        assertThat(Files.size(file)).isEqualTo(8L * 1024 * 1024);
        try (InputStream in = Files.newInputStream(file)) {
            assertThat(in.readNBytes(16)).containsOnly(0);
        }
    }

    /** 대용량: 5GB 결정적 스트림의 해시를 힙과 무관하게 계산한다(W2 AC-2.1의 원본 쪽 준비). */
    @Test
    @Tag("scale")
    void 오기가바이트_스트림도_메모리_일정하게_흘린다() {
        long size = 5L * 1024 * 1024 * 1024;
        assertThat(SyntheticBytes.sha256(1, size)).hasSize(64);
    }
}
