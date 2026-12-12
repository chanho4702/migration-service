package com.platform.migrationservice.jira;

import com.fasterxml.jackson.databind.JsonNode;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Jira가 그려 준 HTML(renderedFields·renderedBody)을 WorkTrack 편집기가 아는 HTML로 다시 짓는다.
 *
 * 원본 노드를 고쳐 쓰지 않고 아는 태그만 새로 만든다 — 모르는 태그·속성·주소는 옮겨질 길이 없다(XSS).
 * 저장할 때 WorkTrack이 허용 목록으로 한 번 더 거른다.
 */
final class JiraHtml {

    /**
     * inlineImage는 본문에 넣을 우리 첨부 id, issue는 원본 이슈 번호로 찾은 우리 이슈 키(실제로 옮긴 것만), user는 짝지은
     * 사람 id. 모르면 null을 돌려준다.
     */
    record Context(String baseUrl, String projectKey, LongFunction<String> issue,
                   Function<ImageRef, Long> inlineImage, Function<String, Long> user) {
    }

    /** id는 주소에서 읽은 첨부 id(없으면 null), filename은 그다음 단서다. */
    record ImageRef(String id, String filename) {
    }

    /** missingImages — 못 찾은 그림 수. 조용히 사라지지 않게 기록으로 남긴다. */
    record Result(String html, int missingImages) {
    }

    private static final Pattern ATTACHMENT = Pattern.compile(
            "/(?:attachment/(?:content|thumbnail)|secure/(?:attachment|thumbnail))/(\\d+)(?:/([^/?#]+))?");
    private static final Pattern LANGUAGE =
            Pattern.compile("(?:code|language|brush)[-:]\\s*([a-z0-9+#-]{1,30})", Pattern.CASE_INSENSITIVE);
    private static final Pattern USER_QUERY = Pattern.compile("[?&](?:name|accountId)=([^&#]+)");
    private static final Set<String> DROP = Set.of("script", "style", "template", "noscript", "iframe", "object", "embed",
            "svg", "math", "head", "title", "meta", "link", "input", "button", "select", "textarea");
    private static final Set<String> BLOCKS = Set.of("p", "div", "section", "article", "ul", "ol", "pre", "blockquote",
            "table", "h1", "h2", "h3", "h4", "h5", "h6", "hr", "dl", "dt", "dd", "form");

    private final Context context;
    private int missingImages;

    private JiraHtml(Context context) {
        this.context = context;
    }

    static Result convert(String html, Context context) {
        if (html == null || html.isBlank()) {
            return new Result("", 0);
        }
        JiraHtml writer = new JiraHtml(context);
        Document out = shell();
        writer.blocks(Jsoup.parseBodyFragment(html).body(), out.body());
        return new Result(out.body().html(), writer.missingImages);
    }

    /** 그려 준 HTML이 없을 때(ADF JSON·위키 마크업 문자열)의 마지막 수단 — 글자만 문단으로. */
    static String plain(JsonNode body) {
        Document out = shell();
        for (String line : plainText(body).split("\\R")) {
            if (!line.isBlank()) {
                out.body().appendElement("p").text(line);
            }
        }
        return out.body().html();
    }

    static String plainText(JsonNode node) {
        StringBuilder out = new StringBuilder();
        plain(node, out);
        return out.toString().trim();
    }

    private static void plain(JsonNode node, StringBuilder out) {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isTextual()) {
            out.append(node.asText());
            return;
        }
        String type = node.path("type").asText("");
        switch (type) {
            case "text" -> out.append(node.path("text").asText(""));
            case "hardBreak" -> out.append('\n');
            case "mention", "emoji", "status" -> out.append(node.path("attrs").path("text").asText(""));
            default -> node.path("content").forEach(child -> plain(child, out));
        }
        if (type.equals("paragraph") || type.equals("heading") || type.equals("codeBlock")) {
            out.append('\n');
        }
    }

    private static Document shell() {
        Document out = Document.createShell("");
        out.outputSettings().prettyPrint(false);
        return out;
    }

    /** 블록만 올 수 있는 자리 — 맨 글자와 인라인 조각은 문단으로 묶는다. */
    private void blocks(Element from, Element to) {
        Element paragraph = null;
        for (Node child : from.childNodes()) {
            if (child instanceof Element e && isBlock(e)) {
                trim(paragraph);
                paragraph = null;
                element(e, to);
            } else if (child instanceof Element || child instanceof TextNode text && (paragraph != null || !text.isBlank())) {
                if (paragraph == null) {
                    paragraph = to.appendElement("p");
                }
                inline(child, paragraph);
            }
        }
        trim(paragraph);
    }

    private static void trim(Element paragraph) {
        if (paragraph != null && paragraph.childNodeSize() == 0) {
            paragraph.remove();
        }
    }

    private static boolean isBlock(Element e) {
        return !DROP.contains(e.normalName())
                && (BLOCKS.contains(e.normalName()) || e.children().stream().anyMatch(JiraHtml::isBlock));
    }

    private void inline(Node child, Element to) {
        if (child instanceof TextNode text) {
            to.appendText(text.getWholeText());
        } else if (child instanceof Element e) {
            element(e, to);
        }
    }

    private void children(Element from, Element to) {
        from.childNodes().forEach(child -> inline(child, to));
    }

    private void element(Element e, Element to) {
        String tag = e.normalName();
        if (DROP.contains(tag)) {
            return;
        }
        switch (tag) {
            case "b", "strong" -> wrap(e, to, "strong");
            case "i", "em", "cite" -> wrap(e, to, "em");
            case "s", "del", "strike" -> wrap(e, to, "s");
            case "code", "tt", "kbd", "samp" -> to.appendElement("code").text(e.wholeText());
            case "br", "hr" -> to.appendElement(tag);
            case "h1", "h2" -> wrap(e, to, "h2");
            case "h3", "h4", "h5", "h6" -> wrap(e, to, "h3");
            case "blockquote" -> quote(e, to);
            case "pre" -> code(e, to);
            case "ul", "ol" -> list(e, to);
            case "table" -> table(e, to);
            case "a" -> link(e, to);
            case "img" -> image(e, to);
            case "div" -> box(e, to);
            // 밑줄·글자색·크기처럼 편집기에 없는 꾸밈은 글자만 남긴다
            default -> {
                if (isBlock(e)) {
                    blocks(e, to);
                } else {
                    children(e, to);
                }
            }
        }
    }

    private void wrap(Element e, Element to, String tag) {
        Element made = to.appendElement(tag);
        children(e, made);
        trim(made);
    }

    private void box(Element e, Element to) {
        if (e.hasClass("code") || e.hasClass("preformatted")) {
            Element header = e.selectFirst(".codeHeader, .preformattedHeader, .panelHeader");
            if (header != null) {
                title(header, to);
            }
            Element pre = e.selectFirst("pre");
            code(pre == null ? e : pre, to);
        } else if (e.hasClass("panel")) {
            quote(e, to);
        } else if (e.hasClass("panelHeader")) {
            title(e, to);
        } else {
            blocks(e, to);
        }
    }

    private static void title(Element header, Element to) {
        if (!header.text().isBlank()) {
            to.appendElement("p").appendElement("strong").text(header.text());
        }
    }

    private void quote(Element e, Element to) {
        Element made = to.appendElement("blockquote");
        blocks(e, made);
        trim(made);
    }

    private static void code(Element e, Element to) {
        Element code = to.appendElement("pre").appendElement("code");
        Element inner = e.selectFirst("code");
        Matcher language = LANGUAGE.matcher(e.className() + " " + e.attr("data-language") + " "
                + (inner == null ? "" : inner.className()));
        if (language.find() && !language.group(1).equalsIgnoreCase("none")) {
            code.attr("class", "language-" + language.group(1).toLowerCase(Locale.ROOT));
        }
        String text = e.wholeText();
        code.text(text.endsWith("\n") ? text.substring(0, text.length() - 1) : text);
    }

    private void list(Element e, Element to) {
        List<Element> items = e.children().stream().filter(c -> c.normalName().equals("li")).toList();
        if (items.isEmpty()) {
            blocks(e, to);
            return;
        }
        boolean tasks = items.stream().allMatch(JiraHtml::isTask);
        Element list = to.appendElement(tasks ? "ul" : e.normalName());
        if (tasks) {
            list.attr("data-type", "taskList");
        } else if (e.normalName().equals("ol") && e.attr("start").matches("\\d{1,6}")) {
            list.attr("start", e.attr("start"));
        }
        for (Element child : e.children()) {
            if (child.normalName().equals("li")) {
                Element li = list.appendElement("li");
                if (tasks) {
                    li.attr("data-type", "taskItem").attr("data-checked", String.valueOf(isChecked(child)));
                }
                blocks(child, li);
                // 편집기의 목록 항목은 문단으로 시작해야 한다
                if (li.childrenSize() == 0 || !li.child(0).normalName().equals("p")) {
                    li.prependElement("p");
                }
            } else if (list.lastElementChild() != null && isBlock(child)) {
                // <ul> 바로 밑에 <ul>을 두는 옛 마크업 — 앞 항목 밑으로 넣는다
                element(child, list.lastElementChild());
            }
        }
    }

    private static boolean isTask(Element li) {
        return li.hasAttr("data-task-state") || "taskItem".equals(li.attr("data-type")) || checkbox(li) != null;
    }

    private static Element checkbox(Element li) {
        Element box = li.selectFirst("input[type=checkbox]");
        return box != null && box.closest("li") == li ? box : null;
    }

    private static boolean isChecked(Element li) {
        Element box = checkbox(li);
        return "DONE".equalsIgnoreCase(li.attr("data-task-state")) || "true".equals(li.attr("data-checked"))
                || box != null && box.hasAttr("checked");
    }

    private void table(Element e, Element to) {
        Element table = to.appendElement("table");
        Element body = table.appendElement("tbody");
        for (Element row : e.select("tr")) {
            if (row.closest("table") != e) {
                continue; // 안쪽 표는 칸 안에서 글자로 풀린다
            }
            Element tr = body.appendElement("tr");
            for (Element cell : row.children()) {
                if (!cell.normalName().equals("td") && !cell.normalName().equals("th")) {
                    continue;
                }
                Element made = tr.appendElement(cell.normalName());
                for (String span : List.of("colspan", "rowspan")) {
                    if (cell.attr(span).matches("[1-9]\\d?")) {
                        made.attr(span, cell.attr(span));
                    }
                }
                if (cell.selectFirst("table") != null) {
                    made.appendElement("p").text(cell.text());
                } else {
                    blocks(cell, made);
                }
                if (made.childNodeSize() == 0) {
                    made.appendElement("p");
                }
            }
            trim(tr);
        }
        if (body.childNodeSize() == 0) {
            table.remove();
        }
    }

    private void link(Element e, Element to) {
        String mentioned = mentionKey(e);
        if (mentioned != null) {
            mention(mentioned, e.text().replaceFirst("^@", "").trim(), to);
            return;
        }
        String href = e.attr("href").trim();
        if (href.startsWith("/") && !href.startsWith("//")) {
            href = origin(context.baseUrl()) + href;
        }
        Long number = ownIssueNumber(href);
        String target = number == null ? null : context.issue().apply(number);
        if (target != null) {
            Element a = to.appendElement("a").attr("href", "/alm/browse/" + target);
            // 글자가 원래 키 그대로면 새 키로 맞춘다
            if (e.text().equals(context.projectKey() + "-" + number)) {
                a.text(target);
            } else {
                children(e, a);
            }
            trim(a);
            return;
        }
        // 첨부로 가는 링크는 글자(파일 이름)만 남긴다 — 파일은 첨부 목록에 있다. 그림을 싼 링크는 그림만 남긴다
        if (ATTACHMENT.matcher(href).find() || !isWeb(href) || e.selectFirst("img") != null || isBlock(e)) {
            children(e, to);
            return;
        }
        Element a = to.appendElement("a").attr("href", href);
        children(e, a);
        if (a.childNodeSize() == 0) {
            a.text(href);
        }
    }

    private void mention(String key, String name, Element to) {
        String label = name.isEmpty() ? key : name;
        Long userId = context.user().apply(key);
        if (userId == null) {
            to.appendText("@" + label);
        } else {
            to.appendElement("span").attr("data-type", "mention").attr("class", "user-mention")
                    .attr("data-id", String.valueOf(userId)).attr("data-label", label).text("@" + label);
        }
    }

    /** 옮기는 프로젝트의 이슈로 가는 주소면 그 번호. */
    private Long ownIssueNumber(String href) {
        String base = context.baseUrl() + "/browse/" + context.projectKey() + "-";
        if (!href.startsWith(base)) {
            return null;
        }
        String number = href.substring(base.length()).replaceFirst("[?#/].*$", "");
        return number.matches("[1-9]\\d{0,8}") ? Long.valueOf(number) : null;
    }

    private static boolean isWeb(String href) {
        if (href.length() > 2000 || href.chars().anyMatch(c -> c <= 0x20)) {
            return false;
        }
        String lower = href.toLowerCase(Locale.ROOT);
        return lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("mailto:");
    }

    /** 클라우드는 accountId, DC는 사용자 이름. 사람 링크가 아니면 null. */
    private static String mentionKey(Element a) {
        if (!a.attr("data-account-id").isBlank()) {
            return a.attr("data-account-id").trim();
        }
        if (!a.hasClass("user-hover")) {
            return null;
        }
        if (!a.attr("rel").isBlank()) {
            return a.attr("rel").trim();
        }
        Matcher query = USER_QUERY.matcher(a.attr("href"));
        return query.find() ? decode(query.group(1)) : null;
    }

    private void image(Element e, Element to) {
        String src = e.attr("src").trim();
        if (e.hasClass("emoticon") || src.contains("/images/icons/")) {
            to.appendText(e.attr("alt"));
            return;
        }
        Matcher matcher = ATTACHMENT.matcher(src);
        boolean attached = matcher.find();
        String named = e.attr("data-filename").isBlank() ? e.attr("alt") : e.attr("data-filename");
        String filename = attached && matcher.group(2) != null ? decode(matcher.group(2)) : named;
        Long id = context.inlineImage().apply(new ImageRef(attached ? matcher.group(1) : null, filename));
        if (id != null) {
            to.appendElement("img").attr("src", "/api/alm/attachments/" + id + "/inline").attr("alt", filename);
        } else if (!attached && isWeb(src) && !src.startsWith(context.baseUrl() + "/")) {
            // 바깥 그림은 싣지 않고 링크로 — 여는 순간 바깥 서버에 접속 기록이 남지 않게
            to.appendElement("a").attr("href", src).text(named.isBlank() ? src : named);
        } else {
            missingImages++;
            to.appendText("[이미지: " + (filename.isBlank() ? "이름 없음" : filename) + "]");
        }
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    private static String origin(String baseUrl) {
        URI uri = URI.create(baseUrl);
        return uri.getScheme() + "://" + uri.getRawAuthority();
    }
}
