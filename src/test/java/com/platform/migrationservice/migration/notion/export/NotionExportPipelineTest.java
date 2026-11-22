package com.platform.migrationservice.migration.notion.export;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.migration.ir.DocumentIrMarkdownContext;
import com.platform.migrationservice.migration.ir.DocumentIrMarkdownWriter;
import com.platform.migrationservice.migration.ir.DocumentIrValidator;
import com.platform.migrationservice.migration.model.MigrationIssueSeverity;
import com.platform.migrationservice.migration.normalization.DocumentIrAssetRole;
import com.platform.migrationservice.migration.normalization.ResolvedMigrationAsset;
import com.platform.migrationservice.migration.notion.NotionNormalizationResult;
import com.platform.migrationservice.migration.notion.export.html.NotionExportLinkResolver;
import com.platform.migrationservice.migration.notion.export.html.NotionHtmlAssetRef;
import com.platform.migrationservice.migration.notion.export.html.NotionHtmlNormalizationRequest;
import com.platform.migrationservice.migration.notion.export.html.NotionHtmlPage;
import com.platform.migrationservice.migration.notion.export.html.NotionHtmlPageNormalizer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 발견 → 페이지마다 HTML 파싱 → 첨부 좌표로 바이트 읽기 → 정규화 → 마크다운까지 한 줄로 태운다
 * (AC-7.1 축소판). 엔진 원장·위키 import는 BE1·W2 몫이라 여기서는 "전송했다고 치고" 첨부를
 * 아카이브에서 직접 읽어 크기·sha256으로 {@link ResolvedMigrationAsset}을 만든다.
 */
class NotionExportPipelineTest {

    @TempDir
    Path temp;

    private final ObjectMapper json = new ObjectMapper();
    private final DocumentIrValidator validator = new DocumentIrValidator(json);
    private final NotionHtmlPageNormalizer normalizer = new NotionHtmlPageNormalizer(json, validator);
    private final DocumentIrMarkdownWriter writer = new DocumentIrMarkdownWriter();
    private final NotionExportScanner scanner = new NotionExportScanner();

    @Test
    void 합성_다중파트_내보내기가_계층_DB_속성_지시자_첨부를_재현한다() throws Exception {
        SyntheticNotionExport.Expected expected = SyntheticNotionExport.seed(42).pages(40).fanout(3)
                .databases(2).rowsPerDatabase(3).attachmentsPerPage(2).parts(3).write(temp);

        try (NotionExportArchive archive = NotionExportArchiveTest.open(expected.partFiles())) {
            InMemoryNotionExportIndex index = new InMemoryNotionExportIndex();
            scanner.scan(archive, index);
            List<String> markdowns = new ArrayList<>();
            Map<String, Integer> errors = new HashMap<>();
            AtomicLong attachments = new AtomicLong();

            List<NotionExportPageRef> refs = new ArrayList<>();
            scanner.forEachPage(archive, index, refs::add);
            for (NotionExportPageRef ref : refs) {
                NotionHtmlPage page;
                try (InputStream input = archive.open(ref.locator())) {
                    page = NotionHtmlPage.parse(input, ref.path(), archive.limits().maxHtmlBytes());
                }
                Map<String, ResolvedMigrationAsset> resolved = new HashMap<>();
                for (NotionHtmlAssetRef asset : page.assetReferences()) {
                    ZipEntryLocator locator = index.asset(asset.path()).orElseThrow();
                    byte[] bytes;
                    try (InputStream input = archive.open(locator)) {
                        bytes = input.readAllBytes();
                    }
                    attachments.incrementAndGet();
                    resolved.put(asset.path(), new ResolvedMigrationAsset("m" + attachments.get(), null,
                            NotionExportPaths.fileName(asset.path()), "application/octet-stream", bytes.length,
                            SyntheticNotionExport.sha256(bytes), DocumentIrAssetRole.ATTACHMENT));
                }
                NotionNormalizationResult result = normalizer.normalize(page, new NotionHtmlNormalizationRequest(
                        "workspace-42", ref, Instant.parse("2026-11-22T00:00:00Z"), "c".repeat(64),
                        "payload://" + ref.pageId(), NotionExportLinkResolver.of(index), resolved));
                validator.validate(result.documentIr());
                assertThat(result.documentIr().at("/source/objectId").asText()).isEqualTo(ref.pageId());
                result.issues().stream().filter(issue -> issue.severity() == MigrationIssueSeverity.ERROR)
                        .forEach(issue -> errors.merge(issue.code(), 1, Integer::sum));
                markdowns.add(writer.write(result.documentIr(), DocumentIrMarkdownContext.none()).markdown());
            }

            assertThat(errors).isEmpty();
            assertThat(attachments.get()).isEqualTo(expected.assetCount());
            String all = String.join("\n\n", markdowns);
            assertThat(all).contains(":::details[접힌 내용]\n숨김\n:::");
            assertThat(all).contains("> \\[!NOTE\\] 안내");
            assertThat(all).contains("::::columns\n:::column\n왼쪽\n:::\n:::column\n오른쪽\n:::\n::::");
            assertThat(all).contains("[file-1.bin](attachment:file-1.bin)");
            assertThat(all).contains("| 이름 | 상태 |");
            assertThat(all).contains(":::properties\n\n| 속성 | 값 |\n| --- | --- |\n| 상태 | :status[완료]{.success} |");
            // 하위 페이지 링크는 전부 대상 id로 풀렸다(미해결 없음)
            assertThat(all).contains("](notion-page:");
            assertThat(markdowns).hasSize((int) expected.pageCount());
        }
    }

    @Test
    void 축소판_2천_페이지_발견이_같은_코드_경로로_돈다() throws Exception {
        assertVirtualTree(2_000, 64L * 1024 * 1024);
    }

    /**
     * AC: 10만 페이지(+첨부 10만) 가상 트리에서 색인 힙이 데이터 크기와 무관하게 상수 배수로 묶인다.
     * 기본 CI에서는 빠진다(`./gradlew scaleTest`로 실행).
     */
    @Test
    @Tag("scale")
    void 십만_페이지_가상_트리의_색인_힙이_상한_안이다() throws Exception {
        assertVirtualTree(100_000, 48L * 1024 * 1024);
    }

    private void assertVirtualTree(int pages, long maxIndexBytes) throws Exception {
        SyntheticNotionExport.Expected expected = SyntheticNotionExport.seed(pages).pages(pages).fanout(10)
                .databases(0).attachmentsPerPage(1).attachmentBytes(16).parts(4).sitemap(false)
                .deflate(false).recordExpectations(false).write(temp);
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        System.gc();
        long before = memory.getHeapMemoryUsage().getUsed();
        try (NotionExportArchive archive = NotionExportArchiveTest.open(expected.partFiles())) {
            InMemoryNotionExportIndex index = new InMemoryNotionExportIndex();
            NotionExportScanSummary summary = scanner.scan(archive, index);
            AtomicLong streamed = new AtomicLong();
            AtomicLong roots = new AtomicLong();
            scanner.forEachPage(archive, index, ref -> {
                streamed.incrementAndGet();
                if (ref.parentId() == null) {
                    roots.incrementAndGet();
                }
            });
            System.gc();
            long after = memory.getHeapMemoryUsage().getUsed();

            assertThat(summary.pages()).isEqualTo(pages);
            assertThat(summary.assets()).isEqualTo(pages);
            assertThat(streamed.get()).isEqualTo(pages);
            assertThat(roots.get()).isEqualTo(10);
            System.out.println("notion-export-index pages=" + pages + " retainedBytes=" + index.retainedBytes()
                    + " heapDelta=" + (after - before));
            assertThat(index.retainedBytes()).isLessThan(maxIndexBytes);
            // 힙 증가는 색인 배열 + 여유(GC 타이밍)로 묶인다 — 경로 문자열을 모으면 이 선을 넘는다
            assertThat(after - before).isLessThan(maxIndexBytes + 64L * 1024 * 1024);
        }
    }
}
