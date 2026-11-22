package com.platform.migrationservice.migration.notion.export;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.migration.ir.DocumentIrMarkdownContext;
import com.platform.migrationservice.migration.ir.DocumentIrMarkdownResult;
import com.platform.migrationservice.migration.ir.DocumentIrMarkdownWriter;
import com.platform.migrationservice.migration.ir.DocumentIrValidator;
import com.platform.migrationservice.migration.normalization.DocumentIrAssetRole;
import com.platform.migrationservice.migration.normalization.MigrationNormalizationIssue;
import com.platform.migrationservice.migration.normalization.ResolvedMigrationAsset;
import com.platform.migrationservice.migration.notion.NotionNormalizationResult;
import com.platform.migrationservice.migration.notion.export.html.NotionHtmlAssetRef;
import com.platform.migrationservice.migration.notion.export.html.NotionHtmlNormalizationRequest;
import com.platform.migrationservice.migration.notion.export.html.NotionHtmlPage;
import com.platform.migrationservice.migration.notion.export.html.NotionHtmlPageNormalizer;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 노션 HTML 내보내기 → IR → 위키 마크다운 골든.
 *
 * 입력 HTML(`fixtures/migration/notion/export/golden/*.html`)은 실제 노션 HTML 내보내기의 구조
 * (article/header/page-body, 블록별 클래스, 항목마다 따로 나오는 목록, KaTeX annotation, 북마크 카드,
 * collection-content 표)를 그대로 따라 손으로 줄인 것이다. 골든 `.md`는 wiki-front 방언의 고정점이어야
 * 한다 — 같은 파일을 프론트 `editor/markdown.test.ts` 왕복 케이스에 올리는 것이 후속(보고서 참조).
 *
 * 골든 재생성: `./gradlew test -Dgolden.write=true` 후 눈으로 확인하고 커밋한다.
 */
class NotionHtmlGoldenTest {

    static final String DIR = "src/test/resources/fixtures/migration/notion/export/golden/";
    static final String PAGE = "릴리스 계획 0f5a1c2e3b4d4e6f8a9b0c1d2e3f4a5b.html";
    static final String ASSET_DIR = "릴리스 계획 0f5a1c2e3b4d4e6f8a9b0c1d2e3f4a5b/";
    static final String CHILD = ASSET_DIR + "하위 문서 22222222000040008000000000000001.html";
    static final String DATABASE = "작업 목록 33333333000040008000000000000001.html";
    static final String ROW = "작업 목록 33333333000040008000000000000001/로그인 개선 44444444000040008000000000000001.html";
    static final String ROW2 = "작업 목록 33333333000040008000000000000001/검색 속도 44444444000040008000000000000002.html";

    private final ObjectMapper json = new ObjectMapper();
    private final DocumentIrValidator validator = new DocumentIrValidator(json);
    private final NotionHtmlPageNormalizer normalizer = new NotionHtmlPageNormalizer(json, validator);
    private final DocumentIrMarkdownWriter writer = new DocumentIrMarkdownWriter();

    @Test
    void 블록_페이지가_위키_지시자로_옮겨진다() throws Exception {
        Rendered rendered = render("blocks", PAGE, "0f5a1c2e-3b4d-4e6f-8a9b-0c1d2e3f4a5b", Map.of(
                ASSET_DIR + "diagram.png", asset("media-diagram", "diagram.png", "image/png", DocumentIrAssetRole.INLINE),
                ASSET_DIR + "runbook.pdf", asset("media-runbook", "runbook.pdf", "application/pdf",
                        DocumentIrAssetRole.ATTACHMENT)));
        String md = rendered.markdown();

        assertThat(md).contains("# 개요");
        assertThat(md).contains("**검색**").contains("*알림*").contains(":c[정리]{.red}")
                .contains("[스펙](https://example.com/spec)");
        assertThat(md).contains("첫 줄\\\n둘째 줄 `npm run build`");
        // 항목마다 따로 나온 목록이 한 목록으로 이어지고, 중첩은 들여쓰기로
        assertThat(md).contains("- 백엔드 배포\n  - 마이그레이션 확인\n- 프론트 배포");
        assertThat(md).contains("1. 빌드\n2. 스모크");
        assertThat(md).contains("- [x] 릴리스 노트 작성\n\n- [ ] 공지 발송");
        assertThat(md).contains(":::details[롤백 절차]\n이전 태그로 되돌립니다.\n:::");
        assertThat(md).contains("> \\[!WARNING\\] 배포 중에는 쓰기를 막습니다.");
        assertThat(md).contains("> 작게 자주 배포한다.");
        assertThat(md).contains("```shell\n./gradlew test\n./gradlew bootJar\n```");
        assertThat(md).contains("$$ E = mc^2 $$");
        // 백슬래시가 든 인라인 수식은 편집기 왕복에서 깨지므로 인라인 코드로 남는다(MATH_INLINE_AS_CODE)
        assertThat(md).contains("처리량은 `n \\log n` 입니다.");
        assertThat(rendered.markdownIssues()).contains(DocumentIrMarkdownWriter.MATH_INLINE_AS_CODE);
        assertThat(md).contains("::::columns\n:::column\n왼쪽\n:::\n:::column\n오른쪽\n:::\n::::");
        assertThat(md).contains("| 단계 | 담당 |\n| --- | --- |\n| 배포 | @김개발 |");
        assertThat(md).contains("::bookmark{url=\"https://github.com/example/repo\" title=\"example/repo: 저장소\"}");
        assertThat(md).contains("![구성도](attachment:diagram.png)");
        assertThat(md).contains("[runbook.pdf](attachment:runbook.pdf)");
        assertThat(md).contains("[하위 문서](notion-page:22222222-0000-4000-8000-000000000001)");
        assertThat(md).doesNotContain("table_of_contents").doesNotContain("katex");

        assertThat(codes(rendered.issues())).contains("NOTION_TABLE_OF_CONTENTS_DROPPED",
                "NOTION_MENTION_REQUIRES_MAPPING");
        assertThat(rendered.document().path("assets")).hasSize(2);
        assertThat(rendered.document().at("/source/objectId").asText()).isEqualTo("0f5a1c2e-3b4d-4e6f-8a9b-0c1d2e3f4a5b");
        golden("blocks", md);
    }

    @Test
    void 데이터베이스는_GFM_표로_제목_셀은_행_페이지_링크로_옮겨진다() throws Exception {
        Rendered rendered = render("database", DATABASE, "33333333-0000-4000-8000-000000000001", Map.of());
        String md = rendered.markdown();

        assertThat(md).contains("| 이름 | 상태 | 태그 | 마감 |");
        assertThat(md).contains("| [로그인 개선](notion-page:44444444-0000-4000-8000-000000000001) | :status[완료]{.success} | "
                + ":status[백엔드]{.info} :status[긴급]{.danger} | @2026년 11월 30일 |");
        // 셀 안의 파이프는 편집기가 `\|`를 지키지 못해 전각 막대로 바뀐다(TABLE_PIPE_REPLACED)
        assertThat(md).contains("검색 ｜ 속도");
        assertThat(rendered.markdownIssues()).contains(DocumentIrMarkdownWriter.TABLE_PIPE_REPLACED);
        assertThat(codes(rendered.issues())).contains("NOTION_DATABASE_VIEW_FLATTENED");
        golden("database", md);
    }

    @Test
    void 행_페이지_속성은_맨_위_properties_블록이_된다() throws Exception {
        Rendered rendered = render("row", ROW, "44444444-0000-4000-8000-000000000001", Map.of());
        String md = rendered.markdown();

        assertThat(md).startsWith(":::properties\n\n| 속성 | 값 |\n| --- | --- |\n");
        assertThat(md).contains("| 상태 | :status[완료]{.success} |");
        assertThat(md).contains("| 태그 | :status[백엔드]{.info} :status[긴급]{.danger} |");
        assertThat(md).contains("| 담당 | @김개발 |");
        assertThat(md).contains("\n\n:::\n\n세션 만료를 늘립니다.");
        golden("row", md);
    }

    @Test
    void 파일명_id와_article_id가_다르면_article_id가_정본이다() throws Exception {
        NotionHtmlPage page = parse("row", ROW);
        NotionExportPageRef ref = new NotionExportPageRef(ROW, "99999999-0000-4000-8000-000000000009", false,
                "로그인 개선", null, 1, new ZipEntryLocator(1, 0, 1, 1, 0, 0));
        NotionNormalizationResult result = normalizer.normalize(page, request(ref, Map.of()));

        assertThat(result.documentIr().at("/source/objectId").asText()).isEqualTo("44444444-0000-4000-8000-000000000001");
        assertThat(codes(result.issues())).contains("NOTION_EXPORT_ID_MISMATCH");
    }

    @Test
    void 전송되지_않은_첨부는_지우지_않고_경고_블록과_ERROR_이슈로_남는다() throws Exception {
        Rendered rendered = render("blocks", PAGE, "0f5a1c2e-3b4d-4e6f-8a9b-0c1d2e3f4a5b", Map.of());

        assertThat(rendered.markdown()).contains("원본 매크로 `image`는 이관되지 않았습니다");
        assertThat(rendered.issues()).filteredOn(issue -> issue.code().equals("NOTION_MEDIA_NOT_COPIED"))
                .hasSize(2);
    }

    @Test
    void 첨부_참조는_페이지_HTML을_빼고_문서_순서로_뽑힌다() throws Exception {
        NotionHtmlPage page = parse("blocks", PAGE);

        List<String> paths = page.assetReferences().stream().map(NotionHtmlAssetRef::path).toList();
        assertThat(paths).containsExactly(ASSET_DIR + "diagram.png", ASSET_DIR + "runbook.pdf");
        assertThat(page.assetReferences().get(0).image()).isTrue();
    }

    /* ── 도구 ─────────────────────────────────────────────── */

    record Rendered(JsonNode document, String markdown, List<MigrationNormalizationIssue> issues,
                    List<String> markdownIssues) {
    }

    private Rendered render(String fixture, String path, String id, Map<String, ResolvedMigrationAsset> assets)
            throws Exception {
        NotionHtmlPage page = parse(fixture, path);
        NotionExportPageRef ref = new NotionExportPageRef(path, id, false,
                NotionExportIds.titleFromName(NotionExportPaths.fileName(path)), null, 0,
                new ZipEntryLocator(1, 0, 10, 10, 0, 0xabcdefL));
        NotionNormalizationResult result = normalizer.normalize(page, request(ref, assets));
        validator.validate(result.documentIr());
        DocumentIrMarkdownResult markdown = writer.write(result.documentIr(), DocumentIrMarkdownContext.none());
        return new Rendered(result.documentIr(), markdown.markdown(), result.issues(),
                markdown.issues().stream().map(issue -> issue.code()).toList());
    }

    private NotionHtmlNormalizationRequest request(NotionExportPageRef ref, Map<String, ResolvedMigrationAsset> assets) {
        Map<String, String> pages = Map.of(
                CHILD, "22222222-0000-4000-8000-000000000001",
                ROW, "44444444-0000-4000-8000-000000000001",
                "작업 목록 33333333000040008000000000000001/검색 속도 44444444000040008000000000000002.html",
                "44444444-0000-4000-8000-000000000002");
        return new NotionHtmlNormalizationRequest("workspace-1", ref, Instant.parse("2026-11-22T00:00:00Z"),
                "a".repeat(64), "payload://notion/1", path -> Optional.ofNullable(pages.get(path)), assets);
    }

    private NotionHtmlPage parse(String fixture, String path) throws Exception {
        try (InputStream input = Files.newInputStream(Path.of(DIR + fixture + ".html"))) {
            return NotionHtmlPage.parse(input, path, 1024 * 1024);
        }
    }

    static ResolvedMigrationAsset asset(String mediaId, String filename, String type, DocumentIrAssetRole role) {
        return new ResolvedMigrationAsset(mediaId, null, filename, type, 10, "b".repeat(64), role);
    }

    private static List<String> codes(List<MigrationNormalizationIssue> issues) {
        return issues.stream().map(MigrationNormalizationIssue::code).toList();
    }

    private static void golden(String name, String markdown) throws Exception {
        Path file = Path.of(DIR + name + ".md");
        if (Boolean.getBoolean("golden.write")) {
            Files.writeString(file, markdown, StandardCharsets.UTF_8);
        }
        assertThat(markdown).isEqualTo(Files.readString(file, StandardCharsets.UTF_8));
    }
}
