package com.platform.migrationservice.migration.confluence.archive;

import com.platform.migrationservice.migration.confluence.archive.index.ExternalSortedIndex;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchiveDates;
import com.platform.migrationservice.migration.confluence.archive.source.ArchiveSource;
import com.platform.migrationservice.migration.confluence.archive.source.RangeReader;
import com.platform.migrationservice.migration.confluence.archive.source.RangeSeekableByteChannel;
import com.platform.migrationservice.migration.confluence.archive.source.ZipArchiveSource;
import org.apache.commons.compress.archivers.zip.Zip64Mode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ArchiveBuildingBlocksTest {

    @TempDir
    Path tmp;

    @Test
    void 외부_정렬_색인은_여러_런을_병합하고_같은_키는_넣은_순서로_준다() throws IOException {
        Path file = tmp.resolve("t.idx");
        Random random = new Random(7);
        Map<Long, List<Integer>> expected = new HashMap<>();
        // 런 용량 100, 행 25,000 → 250런 → 다단 병합(팬인 64)까지 탄다
        try (ExternalSortedIndex.Writer writer = new ExternalSortedIndex.Writer(file, 4, 100)) {
            for (int i = 0; i < 25_000; i++) {
                long key = random.nextInt(3_000) - 1_000L;
                writer.add(key, ByteBuffer.allocate(4).putInt(i).array());
                expected.computeIfAbsent(key, k -> new ArrayList<>()).add(i);
            }
            assertThat(writer.finish()).isEqualTo(25_000);
        }
        try (ExternalSortedIndex.Reader reader = new ExternalSortedIndex.Reader(file)) {
            for (long key = -1_001; key < 2_001; key++) {
                List<Integer> got = reader.lookup(key).stream().map(b -> ByteBuffer.wrap(b).getInt()).toList();
                assertThat(got).as("key " + key).isEqualTo(expected.getOrDefault(key, List.of()));
            }
            List<Long> scanned = new ArrayList<>();
            reader.scan(Long.MIN_VALUE, Long.MAX_VALUE, (k, p) -> scanned.add(k));
            assertThat(scanned).hasSize(25_000).isSorted();
        }
        assertThat(Files.exists(tmp.resolve("t.idx.runs"))).isFalse();
    }

    @Test
    void 빈_색인도_열린다() throws IOException {
        Path file = tmp.resolve("e.idx");
        try (ExternalSortedIndex.Writer writer = new ExternalSortedIndex.Writer(file, 8, 10)) {
            writer.finish();
        }
        try (ExternalSortedIndex.Reader reader = new ExternalSortedIndex.Reader(file)) {
            assertThat(reader.rows()).isZero();
            assertThat(reader.lookup(1)).isEmpty();
        }
    }

    @Test
    void Range_채널_위에서_zip을_랜덤_접근하고_블록만_받는다() throws Exception {
        SyntheticConfluenceArchive.Options o = new SyntheticConfluenceArchive.Options();
        o.pages = 20;
        o.zip64 = Zip64Mode.Always;
        Path zip = tmp.resolve("r.zip");
        SyntheticConfluenceArchive.write(zip, o);
        byte[] bytes = Files.readAllBytes(zip);
        AtomicInteger calls = new AtomicInteger();
        RangeReader reader = new RangeReader() {
            @Override
            public long length() {
                return bytes.length;
            }

            @Override
            public void readFully(long position, byte[] target, int offset, int len) throws IOException {
                if (position + len > bytes.length) {
                    throw new IOException("range out of bounds");
                }
                calls.incrementAndGet();
                System.arraycopy(bytes, (int) position, target, offset, len);
            }

            @Override
            public String label() {
                return "s3://test/r.zip";
            }
        };
        try (ArchiveSource source = new ZipArchiveSource(new RangeSeekableByteChannel(reader, 4096, 4),
                reader.label(), tmp.resolve("w"), ArchiveLimits.defaults())) {
            String name = SyntheticConfluenceArchive.attachmentEntryNames(o, 17).get(1);
            try (InputStream in = source.open(source.find(name).orElseThrow())) {
                assertThat(in.readAllBytes()).isEqualTo(SyntheticConfluenceArchive.attachmentBytes(17, 2, 64));
            }
            assertThat(source.rootCandidates("entities.xml")).containsExactly("entities.xml");
        }
        // 전체를 받지 않는다: 블록 수 < 파일 블록 수 × 2 (중앙 디렉터리 + 엔트리 몇 개)
        assertThat(calls.get()).isLessThan(bytes.length / 4096 * 2 + 10);
    }

    @Test
    void 설명_파일로_스페이스_사이트_Cloud를_가르고_모르는_형식은_거부한다() {
        ExportDescriptor space = ExportDescriptorReader.read(stream(
                "exportType=space\nspaceKey=ENG\ncreatedByBuildNumber=9012\nversionNumber=8.5.4\n"));
        assertThat(space.scope()).isEqualTo(ExportDescriptor.Scope.SPACE);
        assertThat(space.origin()).isEqualTo(ExportDescriptor.Origin.SERVER);
        assertThat(space.buildNumber()).isEqualTo(9012);
        assertThat(space.backupAttachments()).isTrue();

        ExportDescriptor site = ExportDescriptorReader.read(stream("exportType=all\nbackupAttachments=false\n"));
        assertThat(site.scope()).isEqualTo(ExportDescriptor.Scope.SITE);
        assertThat(site.spaceKey()).isNull();
        assertThat(site.backupAttachments()).isFalse();

        assertThat(ExportDescriptorReader.read(stream("exportType=space\nspaceKey=A\nsource=cloud\n")).cloud()).isTrue();

        assertThatThrownBy(() -> ExportDescriptorReader.read(stream("exportType=template\n")))
                .isInstanceOf(ArchiveException.class)
                .extracting("code").isEqualTo(ArchiveCodes.DESCRIPTOR_UNSUPPORTED);
        assertThatThrownBy(() -> ExportDescriptorReader.read(stream("exportType=space\n")))
                .isInstanceOf(ArchiveException.class)
                .extracting("code").isEqualTo(ArchiveCodes.DESCRIPTOR_UNSUPPORTED);
    }

    @Test
    void 날짜는_서버_시간대를_적용해_ISO로_바꾼다() {
        assertThat(ArchiveDates.toIso("2026-01-01 09:00:00.000", ZoneOffset.UTC)).isEqualTo("2026-01-01T09:00:00.000Z");
        assertThat(ArchiveDates.toIso("2026-01-01 09:00:00", ZoneId.of("Asia/Seoul"))).isEqualTo("2026-01-01T00:00:00.000Z");
        assertThat(ArchiveDates.toIso("garbage", ZoneOffset.UTC)).isEqualTo("garbage");
        assertThat(ArchiveDates.toIso(null, ZoneOffset.UTC)).isEmpty();
    }

    private static InputStream stream(String s) {
        return new ByteArrayInputStream(s.getBytes());
    }
}
