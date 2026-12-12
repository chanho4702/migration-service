package com.platform.migrationservice.jira;

import com.fasterxml.jackson.databind.JsonNode;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Jira가 그린 HTML → WorkTrack 편집기 HTML. */
class JiraHtmlTest {

    private static final JiraHtml.Context CONTEXT = new JiraHtml.Context("https://acme.example/jira", "DEMO",
            number -> number == 2 ? "NEW-2" : null,
            ref -> "601".equals(ref.id()) || ref.id() == null && "shot.png".equals(ref.filename()) ? Long.valueOf(77) : null,
            key -> Map.of("mia", 42L, "557058:a-b", 42L).get(key));

    private static String convert(String html) {
        return JiraHtml.convert(html, CONTEXT).html();
    }

    @Test
    void 글자_꾸밈과_제목() {
        assertThat(convert("<h1>가</h1><h4>나</h4><p><b>다</b> <i>라</i> <del>마</del> <ins>바</ins> <tt>사</tt><font color=\"red\">아</font></p>"))
                .isEqualTo("<h2>가</h2><h3>나</h3><p><strong>다</strong> <em>라</em> <s>마</s> 바 <code>사</code>아</p>");
    }

    @Test
    void 코드_상자는_언어를_남기고_꾸밈_태그를_버린다() {
        assertThat(convert("<div class=\"code panel\"><div class=\"codeContent panelContent\"><pre class=\"code-java\">"
                + "<span class=\"code-keyword\">class</span> A {\n  <b>x</b> &lt; y\n}\n</pre></div></div>"))
                .isEqualTo("<pre><code class=\"language-java\">class A {\n  x &lt; y\n}</code></pre>");
        assertThat(convert("<div class=\"preformatted panel\"><div class=\"preformattedContent\"><pre>a  b</pre></div></div>"))
                .isEqualTo("<pre><code>a  b</code></pre>");
    }

    @Test
    void 패널은_인용으로_표는_표로() {
        assertThat(convert("<div class=\"panel\"><div class=\"panelHeader\"><b>주의</b></div><div class=\"panelContent\"><p>내용</p></div></div>"))
                .isEqualTo("<blockquote><p><strong>주의</strong></p><p>내용</p></blockquote>");
        assertThat(convert("<table class=\"confluenceTable\"><tbody><tr><th>가</th><td colspan=\"2\">나</td></tr></tbody></table>"))
                .isEqualTo("<table><tbody><tr><th><p>가</p></th><td colspan=\"2\"><p>나</p></td></tr></tbody></table>");
    }

    @Test
    void 목록과_체크리스트() {
        assertThat(convert("<ul class=\"alternate\"><li>가<ul><li>나</li></ul></li></ul>"))
                .isEqualTo("<ul><li><p>가</p><ul><li><p>나</p></li></ul></li></ul>");
        assertThat(convert("<ul><li><input type=\"checkbox\" checked disabled>가</li><li><input type=\"checkbox\">나</li></ul>"))
                .isEqualTo("<ul data-type=\"taskList\"><li data-type=\"taskItem\" data-checked=\"true\"><p>가</p></li>"
                        + "<li data-type=\"taskItem\" data-checked=\"false\"><p>나</p></li></ul>");
    }

    @Test
    void 멘션은_짝지은_사람만_살리고_나머지는_이름으로() {
        assertThat(convert("<p><a class=\"user-hover\" rel=\"mia\" href=\"/secure/ViewProfile.jspa?name=mia\">Mia</a> "
                + "<a data-account-id=\"557058:a-b\" href=\"/people/x\">@Mia</a> <a class=\"user-hover\" rel=\"jun\" href=\"#\">Jun</a></p>"))
                .isEqualTo("<p><span data-type=\"mention\" class=\"user-mention\" data-id=\"42\" data-label=\"Mia\">@Mia</span> "
                        + "<span data-type=\"mention\" class=\"user-mention\" data-id=\"42\" data-label=\"Mia\">@Mia</span> @Jun</p>");
    }

    @Test
    void 같은_프로젝트_이슈_링크만_우리_주소로() {
        assertThat(convert("<p><a class=\"issue-link\" href=\"https://acme.example/jira/browse/DEMO-2\">DEMO-2</a> "
                + "<a href=\"/jira/browse/OTHER-3\">OTHER-3</a> <a href=\"/jira/browse/DEMO-9\">DEMO-9</a></p>"))
                .isEqualTo("<p><a href=\"/alm/browse/NEW-2\">NEW-2</a> <a href=\"https://acme.example/jira/browse/OTHER-3\">OTHER-3</a> "
                        + "<a href=\"https://acme.example/jira/browse/DEMO-9\">DEMO-9</a></p>");
    }

    @Test
    void 첨부_그림은_우리_주소로_바깥_그림은_링크로_못_찾은_그림은_이름으로() {
        assertThat(convert("<p><img src=\"/jira/secure/attachment/601/shot.png\"></p>"))
                .isEqualTo("<p><img src=\"/api/alm/attachments/77/inline\" alt=\"shot.png\"></p>");
        assertThat(convert("<p><img src=\"https://acme.example/rest/api/3/attachment/content/601\" alt=\"shot.png\"></p>"))
                .isEqualTo("<p><img src=\"/api/alm/attachments/77/inline\" alt=\"shot.png\"></p>");
        assertThat(convert("<p><img src=\"blob:x\" alt=\"shot.png\"></p>")).contains("/attachments/77/inline");
        assertThat(convert("<p><img src=\"https://t.example/p.gif\"></p>"))
                .isEqualTo("<p><a href=\"https://t.example/p.gif\">https://t.example/p.gif</a></p>");
        JiraHtml.Result missing = JiraHtml.convert("<p><img src=\"/secure/attachment/9/gone.png\"></p>", CONTEXT);
        assertThat(missing.html()).isEqualTo("<p>[이미지: gone.png]</p>");
        assertThat(missing.missingImages()).isEqualTo(1);
    }

    @Test
    void 블록_없는_글자는_문단으로_싼다() {
        assertThat(convert("가 <b>나</b><p>다</p>라")).isEqualTo("<p>가 <strong>나</strong></p><p>다</p><p>라</p>");
    }

    @Test
    void 그려_준_HTML이_없으면_글자만_건진다() throws Exception {
        JsonNode adf = FakeAlmImportServer.JSON.readTree("""
                {"type":"doc","content":[{"type":"paragraph","content":[{"type":"text","text":"<b>가"},
                 {"type":"mention","attrs":{"text":"@Mia"}}]},{"type":"paragraph","content":[{"type":"text","text":"나"}]}]}""");
        assertThat(JiraHtml.plain(adf)).isEqualTo("<p>&lt;b&gt;가@Mia</p><p>나</p>");
    }

    /** alm-backend와 함께 쓰는 공격·경계 사례를 그대로 넣는다 — 무엇을 넣어도 허용한 태그와 주소만 나와야 한다. */
    @TestFactory
    List<DynamicTest> 공유_픽스처의_어떤_입력도_위험한_것을_내보내지_않는다() {
        Set<String> tags = Set.of("p", "br", "strong", "em", "s", "code", "pre", "blockquote", "ul", "ol", "li", "hr", "h2",
                "h3", "a", "span", "img", "table", "tbody", "tr", "th", "td");
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode c : FakeAlmImportServer.fixture("html-cases")) {
            tests.add(DynamicTest.dynamicTest(c.get("name").asText(), () -> {
                String out = convert(c.get("html").asText());
                for (Element e : Jsoup.parseBodyFragment(out).body().select("body *")) {
                    assertThat(tags).contains(e.normalName());
                    e.attributes().forEach(a -> assertThat(a.getKey()).doesNotStartWith("on").isNotEqualTo("style"));
                    assertThat(e.attr("href")).doesNotMatch("(?is)\\s*(javascript|data|vbscript).*");
                    if (e.normalName().equals("img")) {
                        assertThat(e.attr("src")).matches("/api/alm/attachments/\\d+/inline");
                    }
                }
                assertThat(out).doesNotContain("alert(1)\"");
            }));
        }
        assertThat(tests).hasSizeGreaterThan(10);
        return tests;
    }
}
