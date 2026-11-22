package com.platform.migrationservice.migration.confluence.archive;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchivePageBundle;
import com.platform.migrationservice.migration.confluence.archive.source.ArchiveSourceResolver;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 규모 검증(./gradlew archiveScaleTest — 테스트 JVM -Xmx256m). 기본 게이트(test)에서는 돌지 않는다.
 *
 * 10만 페이지 × (현재본 + 지난 버전 2 + 본문 3 + 첨부 2 + 첨부 속성 4 + 라벨 0.5 + 댓글 0.4×…) ≈ 130만 객체.
 * 힙이 256MB로 묶여 있으므로 색인이 객체 수에 비례해 힙을 쓰면 OOM으로 실패한다.
 */
@Tag("archive-scale")
class ConfluenceArchiveScaleTest {

    private static final int PAGES = Integer.getInteger("archive.scale.pages", 100_000);

    @TempDir
    Path tmp;

    @Test
    void 십만_페이지_아카이브를_힙_상한_안에서_색인하고_조립한다() throws Exception {
        long maxHeap = Runtime.getRuntime().maxMemory();
        Path mount = Files.createDirectories(tmp.resolve("mount"));
        SyntheticConfluenceArchive.Options o = new SyntheticConfluenceArchive.Options();
        o.pages = PAGES;
        o.historyVersions = 2;
        o.commentEvery = 5;
        o.attachmentBytes = 256;
        o.fanout = 20;
        long t0 = System.nanoTime();
        SyntheticConfluenceArchive.write(mount.resolve("big.zip"), o);
        long genMs = (System.nanoTime() - t0) / 1_000_000;
        long zipBytes = Files.size(mount.resolve("big.zip"));
        resetPeaks();

        ArchiveSourceResolver resolver = new ArchiveSourceResolver(mount, ArchiveLimits.defaults(), null);
        long t1 = System.nanoTime();
        try (ConfluenceArchiveReader reader = ConfluenceArchiveReader.open(resolver, "big.zip", tmp.resolve("w"),
                ArchiveLimits.defaults(), new ObjectMapper(), ZoneOffset.UTC)) {
            long indexMs = (System.nanoTime() - t1) / 1_000_000;
            long indexPeak = heapPeak();

            AtomicLong pages = new AtomicLong();
            long t2 = System.nanoTime();
            reader.forEachPage(null, p -> pages.incrementAndGet());
            long discoverMs = (System.nanoTime() - t2) / 1_000_000;
            assertThat(pages.get()).isEqualTo(PAGES);

            long t3 = System.nanoTime();
            int sample = 2_000;
            for (int k = 0; k < sample; k++) {
                int i = (int) ((long) k * 7919 % PAGES);
                ArchivePageBundle bundle = reader.assemble(Long.toString(SyntheticConfluenceArchive.pageId(i)), 10, true);
                assertThat(bundle.snapshot().at("/content/title").asText()).isEqualTo("Page " + i);
                assertThat(bundle.history()).hasSize(2);
                assertThat(bundle.attachments()).hasSize(2);
                if (k % 100 == 0) {
                    try (InputStream in = reader.openAttachment(reader.locate(bundle.attachments().get(0)))) {
                        assertThat(in.readAllBytes()).isEqualTo(SyntheticConfluenceArchive.attachmentBytes(i, 2, 256));
                    }
                }
            }
            long assembleMs = (System.nanoTime() - t3) / 1_000_000;
            long totalPeak = heapPeak();

            long entitiesBytes = reader.index().layout().entities().size();
            System.out.printf("[archive-scale] pages=%d objects(stored)=%d entities.xml=%dMB zip=%dMB segments=%dMB%n",
                    PAGES, reader.index().storedObjects(), entitiesBytes >> 20, zipBytes >> 20,
                    reader.index().segmentBytes() >> 20);
            System.out.printf("[archive-scale] gen=%dms index=%dms discover=%dms assemble(%d)=%dms "
                            + "maxHeap=%dMB peakHeap(index)=%dMB peakHeap(total)=%dMB%n",
                    genMs, indexMs, discoverMs, sample, assembleMs, maxHeap >> 20, indexPeak >> 20, totalPeak >> 20);
            System.out.printf("[archive-scale] classes=%s%n", reader.index().classCounts());

            assertThat(maxHeap).isLessThanOrEqualTo(300L << 20); // archiveScaleTest가 -Xmx256m으로 돌았는지
            assertThat(reader.index().storedObjects()).isGreaterThan(1_000_000L);
            assertThat(reader.index().segmentBytes()).isLessThan(entitiesBytes); // 스풀 ≤ 원본(기획 목표 30%는 실데이터에서)
        }
    }

    private static void resetPeaks() {
        System.gc();
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                pool.resetPeakUsage();
            }
        }
    }

    private static long heapPeak() {
        long sum = 0;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                sum += pool.getPeakUsage().getUsed();
            }
        }
        return sum;
    }
}
