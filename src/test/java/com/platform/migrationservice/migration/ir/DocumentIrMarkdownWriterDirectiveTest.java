package com.platform.migrationservice.migration.ir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 노션 이관이 쓰는 표시 힌트 → 위키 지시자. 기대 문자열은 wiki-front 왕복 테스트의 고정점을 옮겨 왔다
 * (details.test.ts·macroBlock.test.ts·bookmarkCard.ts·statusLozenge.ts).
 */
class DocumentIrMarkdownWriterDirectiveTest {

    private final ObjectMapper json = new ObjectMapper();
    private final DocumentIrMarkdownWriter writer = new DocumentIrMarkdownWriter();
    private final DocumentIrValidator validator = new DocumentIrValidator(json);

    @Test
    void 토글은_details_지시자이고_컬럼_안이면_그_열만_마커가_길어진다() throws Exception {
        String md = render("""
                [{"id":"c","type":"columns","content":[
                  {"id":"c1","type":"column","content":[
                    {"id":"t","type":"panel","attrs":{"variant":"expand","title":"열 [안] 토글"},"content":[
                      {"id":"p","type":"paragraph","content":[{"id":"x","type":"text","text":"내용"}]}]}]},
                  {"id":"c2","type":"column","content":[
                    {"id":"p2","type":"paragraph","content":[{"id":"y","type":"text","text":"오른쪽"}]}]}]}]
                """);

        // details.test.ts "컬럼 속 토글" 케이스와 같은 문자열
        assertThat(md).isEqualTo(String.join("\n",
                ":::::columns", "::::column", ":::details[열 안 토글]", "내용", ":::", "::::",
                ":::column", "오른쪽", ":::", ":::::"));
    }

    @Test
    void 토글_속_토글은_바깥이_길어지고_제목이_없으면_라벨을_생략한다() throws Exception {
        String md = render("""
                [{"id":"o","type":"panel","attrs":{"variant":"expand","title":"바깥"},"content":[
                  {"id":"p","type":"paragraph","content":[{"id":"x","type":"text","text":"앞 내용"}]},
                  {"id":"i","type":"panel","attrs":{"variant":"expand"},"content":[
                    {"id":"p2","type":"paragraph","content":[{"id":"y","type":"text","text":"안쪽 내용"}]}]}]}]
                """);

        assertThat(md).isEqualTo(String.join("\n",
                "::::details[바깥]", "앞 내용", "", ":::details", "안쪽 내용", ":::", "::::"));
    }

    @Test
    void 속성_표는_properties_블록_사이에_빈_줄을_둔다() throws Exception {
        String md = render("""
                [{"id":"t","type":"table","attrs":{"display":"properties"},"content":[
                  {"id":"r0","type":"tableRow","content":[
                    {"id":"h1","type":"tableHeader","content":[{"id":"hp1","type":"paragraph","content":[{"id":"a","type":"text","text":"항목"}]}]},
                    {"id":"h2","type":"tableHeader","content":[{"id":"hp2","type":"paragraph","content":[{"id":"b","type":"text","text":"값"}]}]}]},
                  {"id":"r1","type":"tableRow","content":[
                    {"id":"c1","type":"tableCell","content":[{"id":"cp1","type":"paragraph","content":[{"id":"c","type":"text","text":"상태"}]}]},
                    {"id":"c2","type":"tableCell","content":[{"id":"cp2","type":"paragraph","content":[
                      {"id":"d","type":"text","text":"진행 중","attrs":{"statusAppearance":"info"}}]}]}]}]}]
                """);

        // macroBlock.test.ts의 :::properties 왕복 고정점과 같은 꼴
        assertThat(md).isEqualTo(":::properties\n\n| 항목 | 값 |\n| --- | --- |\n| 상태 | :status[진행 중]{.info} |\n\n:::");
    }

    @Test
    void 북마크_수식_상태_배지() throws Exception {
        String md = render("""
                [{"id":"b","type":"paragraph","attrs":{"display":"bookmark","url":"https://example.com/a","title":"제목 \\"따옴표\\" {x}"},
                  "content":[{"id":"bt","type":"text","text":"제목"}]},
                 {"id":"bad","type":"paragraph","attrs":{"display":"bookmark","url":"javascript:alert(1)","title":"x"},
                  "content":[{"id":"bt2","type":"text","text":"남는 글자"}]},
                 {"id":"m","type":"paragraph","attrs":{"display":"math"},"content":[{"id":"mt","type":"text","text":"a_1 *\\n b_2"}]},
                 {"id":"s","type":"paragraph","content":[
                   {"id":"s1","type":"text","text":"상태 "},
                   {"id":"s2","type":"text","text":"완[료]","attrs":{"statusAppearance":"success"}},
                   {"id":"s3","type":"text","text":" 모름","attrs":{"statusAppearance":"purple"}},
                   {"id":"s4","type":"text","text":" 식 "},
                   {"id":"s5","type":"text","text":"x^2","attrs":{"display":"math"}}]}]
                """);

        assertThat(md).contains("::bookmark{url=\"https://example.com/a\" title=\"제목 따옴표 x\"}");
        assertThat(md).contains("\n\n남는 글자\n\n");
        assertThat(md).contains("$$ a_1 * b_2 $$");
        assertThat(md).contains("상태 :status[완료]{.success} 모름 식 $$ x^2 $$");
    }

    /**
     * 셀 파이프는 GFM `\|`(편집기 tableMarkdown.ts와 같은 고정점), 백슬래시 든 인라인 수식은 편집기가
     * 이스케이프해 깨뜨리므로 인라인 코드로(markdown.migrationGolden.test.ts 실측).
     */
    @Test
    void 셀_파이프는_GFM_이스케이프_백슬래시_인라인_수식은_인라인_코드로_쓴다() throws Exception {
        String md = render("""
                [{"id":"t","type":"table","content":[
                  {"id":"r","type":"tableRow","content":[
                    {"id":"c","type":"tableCell","content":[{"id":"p","type":"paragraph","content":[{"id":"x","type":"text","text":"a | b"}]}]}]}]},
                 {"id":"q","type":"paragraph","content":[
                   {"id":"m","type":"text","text":"n \\\\log n","attrs":{"display":"math"}}]}]
                """);

        assertThat(md).contains("| a \\| b |");
        assertThat(md).contains("`n \\log n`");
    }

    private String render(String content) throws Exception {
        JsonNode document = json.readTree("""
                {"schemaVersion":1,"documentId":"notion:test","title":"t",
                 "source":{"provider":"notion","instanceId":"w","objectId":"o","capturedAt":"2026-11-22T00:00:00Z",
                           "checksum":"%s","payloadRef":"p"},
                 "assets":[],"root":{"id":"root","type":"doc","content":%s}}
                """.formatted("a".repeat(64), content));
        validator.validate(document);
        return writer.write(document, DocumentIrMarkdownContext.none()).markdown();
    }
}
