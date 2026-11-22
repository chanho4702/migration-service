package com.platform.migrationservice.migration.notion.export.html;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.ir.DocumentIrMarkdownWriter;
import com.platform.migrationservice.migration.ir.DocumentIrValidator;
import com.platform.migrationservice.migration.model.MigrationIssueSeverity;
import com.platform.migrationservice.migration.model.MigrationObjectMapping;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.normalization.MigrationNormalizationIssue;
import com.platform.migrationservice.migration.normalization.ResolvedMigrationAsset;
import com.platform.migrationservice.migration.notion.NotionNormalizationCode;
import com.platform.migrationservice.migration.notion.NotionNormalizationException;
import com.platform.migrationservice.migration.notion.NotionNormalizationResult;
import com.platform.migrationservice.migration.notion.NotionPageReference;
import com.platform.migrationservice.migration.notion.export.NotionExportPaths;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 노션 HTML 내보내기 페이지 → Document IR v1. API 정규화기({@code NotionPageSnapshotNormalizer})와
 * <b>같은 IR 계약</b>을 지키고, 마크다운은 기존 {@link DocumentIrMarkdownWriter}가 쓴다.
 *
 * <h2>매핑(노션 HTML → IR → 위키 마크다운)</h2>
 * <table>
 *   <tr><td>p · h1~h3(4는 눕힘)</td><td>paragraph · heading</td></tr>
 *   <tr><td>ul.bulleted-list · ol.numbered-list(항목마다 따로 나오는 목록을 이어 붙임)</td><td>bulletList · orderedList</td></tr>
 *   <tr><td>ul.to-do-list(div.checkbox-on/off)</td><td>taskList({@code - [ ]})</td></tr>
 *   <tr><td>ul.toggle &gt; details/summary</td><td>panel variant=expand → {@code :::details[제목]}</td></tr>
 *   <tr><td>figure.callout(block-color-*)</td><td>panel → {@code > [!NOTE]}·TIP·WARNING·CAUTION</td></tr>
 *   <tr><td>blockquote · pre.code · hr</td><td>blockquote · codeBlock · horizontalRule</td></tr>
 *   <tr><td>figure.equation · span.notion-text-equation-token</td><td>{@code $$ … $$}(display=math)</td></tr>
 *   <tr><td>table.simple-table</td><td>table(GFM)</td></tr>
 *   <tr><td>div.column-list &gt; div.column</td><td>columns → {@code ::::columns}</td></tr>
 *   <tr><td>figure.image · div.source 첨부</td><td>image · attachment(전송된 자산만)</td></tr>
 *   <tr><td>figure &gt; a.bookmark</td><td>{@code ::bookmark{url= title=}}(display=bookmark)</td></tr>
 *   <tr><td>figure.link-to-page · 본문 상대 링크</td><td>pageLink {@code notion-page:<id>}(W5가 위키 링크로)</td></tr>
 *   <tr><td>span.user · time</td><td>mention(텍스트화) · 텍스트</td></tr>
 *   <tr><td>header table.properties</td><td>{@code :::properties} 2열 표(select/status → {@code :status[]})</td></tr>
 *   <tr><td>table.collection-content(데이터베이스)</td><td>GFM 표, 제목 셀은 행 페이지 링크</td></tr>
 * </table>
 *
 * <p>모르는 요소는 지우지 않는다 — 원문 HTML을 코드 블록으로 남기고 이슈를 단다(기획 R-03: 노션
 * 내보내기 형식은 비공개라 바뀔 수 있다). 목차(nav)는 위키가 스스로 만들므로 버리고 INFO로 남긴다.</p>
 */
@Component
public final class NotionHtmlPageNormalizer {

    /** 원문 HTML 보존 코드 블록의 상한 — 거대한 임베드가 문서를 채우지 않게. */
    static final int UNKNOWN_HTML_LIMIT = 8 * 1024;

    private static final Pattern BLOCK_COLOR = Pattern.compile("block-color-([a-z]+)");
    private static final Pattern HIGHLIGHT = Pattern.compile("highlight-([a-z]+)");
    private static final Pattern SELECT_COLOR = Pattern.compile("select-value-color-([a-z]+)");
    private static final Pattern WIDTH_PERCENT = Pattern.compile("width:\\s*([\\d.]+)%");
    private static final Pattern WIDTH_RATIO = Pattern.compile("\\*\\s*([\\d.]+)\\s*\\)\\s*;?\\s*$");
    private static final Pattern IR_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$");
    private static final Set<String> BLOCK_TAGS = Set.of(
            "p", "h1", "h2", "h3", "h4", "h5", "h6", "ul", "ol", "div", "figure", "blockquote", "pre",
            "table", "hr", "details", "nav", "section", "article", "header", "footer", "aside", "dl",
            "iframe", "video", "audio", "form");
    private static final Set<String> SKIPPED_TAGS = Set.of("style", "script", "link", "meta", "noscript", "template");

    private final ObjectMapper objectMapper;
    private final DocumentIrValidator documentIrValidator;

    public NotionHtmlPageNormalizer(ObjectMapper objectMapper, DocumentIrValidator documentIrValidator) {
        this.objectMapper = objectMapper;
        this.documentIrValidator = documentIrValidator;
    }

    public NotionNormalizationResult normalize(NotionHtmlPage page, NotionHtmlNormalizationRequest request) {
        if (page == null || request == null || request.page() == null) {
            throw new NotionNormalizationException(NotionNormalizationCode.INVALID_EXPORT_HTML, "/");
        }
        if (request.capturedAt() == null) {
            throw new NotionNormalizationException(NotionNormalizationCode.INVALID_EXPORT_HTML, "/$metadata/capturedAt");
        }
        Context context = new Context(request, page.path());

        String pageId = request.page().pageId();
        Optional<String> articleId = page.articleId();
        if (articleId.isPresent() && !articleId.get().equals(pageId)) {
            // 파일명 후보는 공식 계약이 아니다(R-12). HTML이 싣는 페이지 id가 정본이다.
            context.issue(request.page().syntheticId() ? MigrationIssueSeverity.INFO : MigrationIssueSeverity.WARNING,
                    request.page().syntheticId() ? "NOTION_EXPORT_ID_FROM_ARTICLE" : "NOTION_EXPORT_ID_MISMATCH",
                    "/" + page.path());
            pageId = articleId.get();
        }

        String title = page.title().isBlank() ? request.page().title() : page.title();
        if (title == null || title.isBlank()) {
            title = "Untitled";
            context.issue(MigrationIssueSeverity.INFO, "NOTION_PAGE_TITLE_MISSING", "/" + page.path());
        }
        if (title.codePointCount(0, title.length()) > 255) {
            title = title.substring(0, title.offsetByCodePoints(0, 255));
            context.issue(MigrationIssueSeverity.WARNING, "NOTION_PAGE_TITLE_TRUNCATED", "/" + page.path());
        }

        ArrayNode content = objectMapper.createArrayNode();
        Element article = page.document().selectFirst("article");
        Element scope = article != null ? article : page.document().body();
        Element header = scope.selectFirst("> header");
        if (header != null) {
            Element properties = header.selectFirst("table.properties");
            if (properties != null) {
                ObjectNode table = propertiesTable(context, properties);
                if (table != null) {
                    content.add(table);
                }
            }
            if (header.selectFirst("img.page-cover-image") != null) {
                context.issue(MigrationIssueSeverity.INFO, "NOTION_PAGE_COVER_DROPPED", "/" + page.path());
            }
        }
        for (Element child : scope.children()) {
            if ("header".equals(child.tagName())) {
                continue;
            }
            appendMixed(context, child.hasClass("page-body") ? child : wrap(child), content);
        }

        ObjectNode document = objectMapper.createObjectNode();
        document.put("schemaVersion", 1);
        document.put("documentId", "notion:" + MigrationObjectMapping.sourceKeyFor(
                MigrationProvider.NOTION, request.sourceInstanceId(), pageId));
        document.put("title", title);
        ObjectNode source = document.putObject("source");
        source.put("provider", "notion");
        source.put("instanceId", request.sourceInstanceId());
        source.put("objectId", pageId);
        // 내보내기에는 last_edited_time이 없다. 같은 아카이브 계열 사이의 델타 판정은 엔트리 CRC·크기로 한다.
        source.put("sourceVersion", "export:" + Long.toHexString(request.page().locator().crc32())
                + ":" + request.page().locator().size());
        source.put("capturedAt", request.capturedAt().toString());
        source.put("checksum", request.sourceChecksum());
        source.put("payloadRef", request.payloadRef());
        document.set("assets", context.assets);
        ObjectNode root = document.putObject("root");
        root.put("id", context.uniqueId(pageId + ":root"));
        root.put("type", "doc");
        root.set("content", content);

        documentIrValidator.validate(document);
        return new NotionNormalizationResult(document, context.issues);
    }

    /* ── 블록 ─────────────────────────────────────────────── */

    /**
     * 섞인 내용(인라인 + 블록)을 블록 목록으로. 인라인 줄은 문단 하나로 묶고, 노션이 항목마다 따로
     * 내보내는 목록({@code <ul>} 하나에 {@code <li>} 하나)은 이어 붙인다.
     */
    private void appendMixed(Context context, Element container, ArrayNode out) {
        ArrayNode inlineRun = null;
        ObjectNode openList = null;
        String openListKind = null;
        for (Node node : container.childNodes()) {
            if (node instanceof TextNode text) {
                if (text.getWholeText().isBlank()) {
                    continue;
                }
                if (inlineRun == null) {
                    inlineRun = objectMapper.createArrayNode();
                }
                appendInline(context, node, Marks.NONE, inlineRun);
                openList = null;
                continue;
            }
            if (!(node instanceof Element element)) {
                continue;
            }
            String tag = element.tagName();
            if (SKIPPED_TAGS.contains(tag)) {
                if ("script".equals(tag)) {
                    context.issue(MigrationIssueSeverity.WARNING, "NOTION_EXPORT_SCRIPT_DROPPED", context.path(element));
                }
                continue;
            }
            if (!BLOCK_TAGS.contains(tag)) {
                if (inlineRun == null) {
                    inlineRun = objectMapper.createArrayNode();
                }
                appendInline(context, element, Marks.NONE, inlineRun);
                openList = null;
                continue;
            }
            if (inlineRun != null) {
                flushParagraph(context, inlineRun, out);
                inlineRun = null;
            }
            String listKind = listKind(element);
            if (listKind != null) {
                if (openList != null && listKind.equals(openListKind) && !"toggle".equals(listKind)) {
                    appendListItems(context, element, listKind, openList.withArray("content"));
                    continue;
                }
                if ("toggle".equals(listKind)) {
                    for (Element item : element.children()) {
                        if ("li".equals(item.tagName())) {
                            out.add(toggle(context, item.selectFirst("> details"), item));
                        }
                    }
                    openList = null;
                    continue;
                }
                ObjectNode list = block(context, element, listType(listKind));
                if ("numbered".equals(listKind) && element.hasAttr("start")) {
                    int start = parseInt(element.attr("start"), 1);
                    if (start != 1) {
                        list.putObject("attrs").put("start", start);
                    }
                }
                appendListItems(context, element, listKind, list.putArray("content"));
                out.add(list);
                openList = list;
                openListKind = listKind;
                continue;
            }
            openList = null;
            appendBlockElement(context, element, out);
        }
        if (inlineRun != null) {
            flushParagraph(context, inlineRun, out);
        }
    }

    private void appendBlockElement(Context context, Element element, ArrayNode out) {
        String tag = element.tagName();
        switch (tag) {
            case "p" -> {
                ObjectNode paragraph = block(context, element, "paragraph");
                ArrayNode inline = paragraph.putArray("content");
                appendInlineChildren(context, element, Marks.NONE, inline);
                out.add(paragraph);
            }
            case "h1", "h2", "h3", "h4", "h5", "h6" -> {
                ObjectNode heading = block(context, element, "heading");
                heading.putObject("attrs").put("level", tag.charAt(1) - '0');
                appendInlineChildren(context, element, Marks.NONE, heading.putArray("content"));
                out.add(heading);
            }
            case "details" -> out.add(toggle(context, element, element));
            case "blockquote" -> {
                ObjectNode quote = block(context, element, "blockquote");
                appendMixed(context, element, quote.putArray("content"));
                out.add(quote);
            }
            case "pre" -> out.add(codeBlock(context, element));
            case "hr" -> out.add(block(context, element, "horizontalRule"));
            case "table" -> out.add(table(context, element));
            case "figure" -> figure(context, element, out);
            case "nav" -> context.issue(MigrationIssueSeverity.INFO, "NOTION_TABLE_OF_CONTENTS_DROPPED",
                    context.path(element));
            case "iframe", "video", "audio" -> embed(context, element, element.attr("src"), "", out);
            case "div", "section", "article", "aside", "footer" -> division(context, element, out);
            default -> unknown(context, element, out);
        }
    }

    private void division(Context context, Element element, ArrayNode out) {
        if (element.hasClass("column-list")) {
            out.add(columns(context, element));
            return;
        }
        if (element.hasClass("collection-content")) {
            // 페이지 안 인라인 데이터베이스 — 제목(h4.collection-title) + 행 표
            Element caption = element.selectFirst("> .collection-title");
            if (caption != null && !caption.text().isBlank()) {
                ObjectNode heading = block(context, caption, "heading");
                heading.putObject("attrs").put("level", 3);
                appendInlineChildren(context, caption, Marks.NONE, heading.putArray("content"));
                out.add(heading);
            }
            for (Element table : element.select("> table")) {
                out.add(table(context, table));
            }
            return;
        }
        // indented·page-body·래퍼 div는 내용만 끌어올린다
        appendMixed(context, element, out);
    }

    private void figure(Context context, Element figure, ArrayNode out) {
        if (figure.hasClass("callout")) {
            out.add(callout(context, figure));
            return;
        }
        if (figure.hasClass("equation")) {
            out.add(mathBlock(context, figure));
            return;
        }
        Element bookmark = figure.selectFirst("a.bookmark");
        if (bookmark != null) {
            String title = NotionHtmlPage.text(bookmark.selectFirst(".bookmark-title"));
            embed(context, figure, bookmark.attr("href"), title, out);
            return;
        }
        if (figure.hasClass("link-to-page")) {
            Element anchor = figure.selectFirst("a[href]");
            ObjectNode paragraph = block(context, figure, "paragraph");
            ArrayNode inline = paragraph.putArray("content");
            if (anchor != null) {
                appendInline(context, anchor, Marks.NONE, inline);
            }
            out.add(paragraph);
            return;
        }
        Element image = figure.selectFirst("img[src]");
        if (figure.hasClass("image") || (image != null && figure.selectFirst(".source") == null)) {
            if (image != null) {
                out.add(media(context, figure, image.attr("src"), true, captionOf(figure, image.attr("alt"))));
                return;
            }
        }
        Element source = figure.selectFirst(".source a[href], a.source[href]");
        if (source != null) {
            String href = source.attr("href");
            if (NotionExportPaths.isExternal(href)) {
                embed(context, figure, href, NotionHtmlPage.text(source), out);
            } else {
                out.add(media(context, figure, href, false, NotionHtmlPage.text(source)));
            }
            return;
        }
        Element frame = figure.selectFirst("iframe[src], video[src], audio[src]");
        if (frame != null) {
            embed(context, figure, frame.attr("src"), captionOf(figure, ""), out);
            return;
        }
        appendMixed(context, figure, out);
    }

    private ObjectNode callout(Context context, Element figure) {
        ObjectNode panel = block(context, figure, "panel");
        ObjectNode attrs = panel.putObject("attrs");
        String color = firstMatch(BLOCK_COLOR, figure.className()).orElse("default");
        attrs.put("variant", calloutVariant(color));
        if (!"default".equals(color)) {
            attrs.put("sourceColor", color);
        }
        ArrayNode content = panel.putArray("content");
        for (Element child : figure.children()) {
            Element icon = child.selectFirst(".icon");
            if (icon != null && child.text().strip().equals(icon.text().strip())
                    && child.select("p, ul, ol, figure, table").isEmpty()) {
                if (!icon.text().isBlank()) {
                    attrs.put("icon", icon.text().strip());
                }
                continue;
            }
            appendMixed(context, wrap(child), content);
        }
        return panel;
    }

    private ObjectNode toggle(Context context, Element details, Element owner) {
        ObjectNode panel = block(context, owner, "panel");
        ObjectNode attrs = panel.putObject("attrs");
        attrs.put("variant", DocumentIrMarkdownWriter.PANEL_EXPAND);
        ArrayNode content = panel.putArray("content");
        if (details == null) {
            appendMixed(context, owner, content);
            return panel;
        }
        Element summary = details.selectFirst("> summary");
        if (summary != null) {
            attrs.put("title", summary.text().strip());
        }
        for (Node node : details.childNodes()) {
            if (node == summary) {
                continue;
            }
            Element holder = new Element("div");
            // 원본 트리를 옮기지 않고 얕은 사본 컨테이너로 감싼다
            holder.appendChild(node.clone());
            appendMixed(context, holder, content);
        }
        return panel;
    }

    private ObjectNode codeBlock(Context context, Element pre) {
        ObjectNode code = block(context, pre, "codeBlock");
        Element inner = pre.selectFirst("> code");
        String text = inner != null ? inner.wholeText() : pre.wholeText();
        String language = "";
        if (inner != null) {
            for (String name : inner.classNames()) {
                if (name.startsWith("language-")) {
                    language = name.substring("language-".length()).toLowerCase(Locale.ROOT).replace(' ', '-');
                }
            }
        }
        if ("plain-text".equals(language) || "plain".equals(language)) {
            language = "";
        }
        if (!language.isBlank()) {
            code.putObject("attrs").put("language", language);
        }
        ArrayNode content = code.putArray("content");
        if (!text.isEmpty()) {
            ObjectNode node = context.textNode(text);
            content.add(node);
        }
        return code;
    }

    private ObjectNode mathBlock(Context context, Element figure) {
        ObjectNode paragraph = block(context, figure, "paragraph");
        paragraph.putObject("attrs").put("display", DocumentIrMarkdownWriter.DISPLAY_MATH);
        String tex = tex(figure);
        ArrayNode content = paragraph.putArray("content");
        content.add(context.textNode(tex));
        if (tex.isBlank()) {
            context.issue(MigrationIssueSeverity.WARNING, "NOTION_EQUATION_EMPTY", context.path(figure));
        }
        return paragraph;
    }

    private ObjectNode columns(Context context, Element list) {
        ObjectNode columns = block(context, list, "columns");
        ArrayNode content = columns.putArray("content");
        List<Element> items = list.children().stream().filter(child -> child.hasClass("column")).toList();
        List<Double> widths = new ArrayList<>();
        for (Element column : items) {
            widths.add(columnWidth(column.attr("style")));
        }
        boolean uneven = widths.stream().allMatch(width -> width > 0) && widths.stream().distinct().count() > 1;
        for (int index = 0; index < items.size(); index++) {
            Element item = items.get(index);
            ObjectNode column = block(context, item, "column");
            if (uneven) {
                column.putObject("attrs").put("width", Math.round(widths.get(index) * 10) / 10.0);
            }
            appendMixed(context, item, column.putArray("content"));
            content.add(column);
        }
        return columns;
    }

    private ObjectNode media(Context context, Element owner, String href, boolean image, String caption) {
        Optional<String> path = NotionExportPaths.resolveRelative(context.pagePath, href);
        if (path.isEmpty()) {
            if (NotionExportPaths.isExternal(href) && isSafeHref(href)) {
                // 외부 URL 이미지는 받지 않는다(SSRF·라이선스) — 링크로 남긴다.
                context.issue(MigrationIssueSeverity.WARNING, "NOTION_EXTERNAL_MEDIA_LINKED", context.path(owner));
                return linkParagraph(context, owner, href, caption.isBlank() ? href : caption);
            }
            return opaque(context, owner, image ? "image" : "file", "NOTION_MEDIA_UNRESOLVED",
                    MigrationIssueSeverity.ERROR);
        }
        ResolvedMigrationAsset asset = context.request.resolvedAssetsByPath().get(path.get());
        if (asset == null) {
            return opaque(context, owner, image ? "image" : "file", "NOTION_MEDIA_NOT_COPIED",
                    MigrationIssueSeverity.ERROR);
        }
        context.declare(asset);
        ObjectNode node = block(context, owner, image ? "image" : "attachment");
        ObjectNode attrs = node.putObject("attrs");
        attrs.put("mediaId", asset.mediaId());
        if (!caption.isBlank()) {
            attrs.put(image ? "alt" : "label", caption);
            if (image) {
                attrs.put("caption", caption);
            }
        }
        return node;
    }

    /** 북마크·임베드 — {@code ::bookmark{}}로 승격되는 문단(안전한 http(s)만). */
    private void embed(Context context, Element owner, String href, String title, ArrayNode out) {
        if (href == null || href.isBlank() || !NotionExportPaths.isExternal(href) || !isSafeHref(href)
                || href.toLowerCase(Locale.ROOT).startsWith("mailto:")) {
            out.add(opaque(context, owner, "embed", "NOTION_EMBED_UNSUPPORTED", MigrationIssueSeverity.WARNING));
            return;
        }
        ObjectNode paragraph = linkParagraph(context, owner, href, title.isBlank() ? href : title);
        ObjectNode attrs = paragraph.putObject("attrs");
        attrs.put("display", DocumentIrMarkdownWriter.DISPLAY_BOOKMARK);
        attrs.put("url", href);
        attrs.put("title", title);
        out.add(paragraph);
    }

    private ObjectNode linkParagraph(Context context, Element owner, String href, String label) {
        ObjectNode paragraph = block(context, owner, "paragraph");
        ObjectNode text = context.textNode(label);
        ArrayNode marks = text.putArray("marks");
        marks.addObject().put("type", "link").putObject("attrs").put("href", href);
        paragraph.putArray("content").add(text);
        return paragraph;
    }

    /* ── 목록 ─────────────────────────────────────────────── */

    private static String listKind(Element element) {
        String tag = element.tagName();
        if (!"ul".equals(tag) && !"ol".equals(tag)) {
            return null;
        }
        if (element.hasClass("to-do-list")) {
            return "todo";
        }
        if (element.hasClass("toggle")) {
            return "toggle";
        }
        return "ol".equals(tag) ? "numbered" : "bulleted";
    }

    private static String listType(String kind) {
        return switch (kind) {
            case "todo" -> "taskList";
            case "numbered" -> "orderedList";
            default -> "bulletList";
        };
    }

    private void appendListItems(Context context, Element list, String kind, ArrayNode items) {
        for (Element item : list.children()) {
            if (!"li".equals(item.tagName())) {
                continue;
            }
            if ("todo".equals(kind)) {
                items.add(taskItem(context, item));
                continue;
            }
            ObjectNode listItem = block(context, item, "listItem");
            ArrayNode content = listItem.putArray("content");
            appendMixed(context, item, content);
            if (content.isEmpty() || !"paragraph".equals(content.get(0).path("type").asText())) {
                ObjectNode empty = context.generated("paragraph");
                empty.putArray("content");
                content.insert(0, empty);
            }
            items.add(listItem);
        }
    }

    private ObjectNode taskItem(Context context, Element item) {
        ObjectNode task = block(context, item, "taskItem");
        Element checkbox = item.selectFirst(".checkbox");
        task.putObject("attrs").put("checked", checkbox != null && checkbox.hasClass("checkbox-on"));
        ArrayNode content = task.putArray("content");
        ObjectNode paragraph = context.generated("paragraph");
        ArrayNode inline = paragraph.putArray("content");
        content.add(paragraph);
        for (Node node : item.childNodes()) {
            if (node instanceof Element element) {
                if (element.hasClass("checkbox")) {
                    continue;
                }
                if (element.hasClass("indented") || BLOCK_TAGS.contains(element.tagName())) {
                    appendMixed(context, wrap(element), content);
                    continue;
                }
            }
            appendInline(context, node, Marks.NONE, inline);
        }
        trimInline(inline);
        return task;
    }

    /* ── 표 ───────────────────────────────────────────────── */

    private ObjectNode table(Context context, Element table) {
        ObjectNode result = block(context, table, "table");
        ArrayNode rows = result.putArray("content");
        boolean database = table.hasClass("collection-content");
        for (Element row : table.select("> thead > tr, > tbody > tr, > tr")) {
            boolean headerRow = row.parent() != null && "thead".equals(row.parent().tagName());
            ObjectNode tableRow = block(context, row, "tableRow");
            ArrayNode cells = tableRow.putArray("content");
            for (Element cell : row.children()) {
                if (!"td".equals(cell.tagName()) && !"th".equals(cell.tagName())) {
                    continue;
                }
                boolean header = headerRow || ("th".equals(cell.tagName()) && !database);
                ObjectNode tableCell = block(context, cell, header ? "tableHeader" : "tableCell");
                int colSpan = parseInt(cell.attr("colspan"), 1);
                int rowSpan = parseInt(cell.attr("rowspan"), 1);
                if (colSpan > 1 || rowSpan > 1) {
                    ObjectNode attrs = tableCell.putObject("attrs");
                    if (colSpan > 1) {
                        attrs.put("colSpan", colSpan);
                    }
                    if (rowSpan > 1) {
                        attrs.put("rowSpan", rowSpan);
                    }
                }
                ArrayNode content = tableCell.putArray("content");
                Element copy = cell.clone();
                copy.select(".property-icon, svg").remove();
                appendMixed(context, copy, content);
                cells.add(tableCell);
            }
            rows.add(tableRow);
        }
        if (database && table.selectFirst("> tbody > tr") == null) {
            context.issue(MigrationIssueSeverity.INFO, "NOTION_DATABASE_EMPTY", context.path(table));
        }
        if (database) {
            // 내보내기는 기본 보기 하나만 싣는다 — 필터·정렬·다른 보기는 원본에만 있다(Codex §3.2).
            context.issue(MigrationIssueSeverity.INFO, "NOTION_DATABASE_VIEW_FLATTENED", context.path(table));
        }
        return result;
    }

    /** 헤더의 행 속성 표 → {@code :::properties} 2열 표. 값이 전부 비면 만들지 않는다. */
    private ObjectNode propertiesTable(Context context, Element properties) {
        ObjectNode table = block(context, properties, "table");
        table.putObject("attrs").put("display", DocumentIrMarkdownWriter.DISPLAY_PROPERTIES);
        ArrayNode rows = table.putArray("content");
        ObjectNode head = context.generated("tableRow");
        ArrayNode headCells = head.putArray("content");
        headCells.add(simpleCell(context, "tableHeader", "속성"));
        headCells.add(simpleCell(context, "tableHeader", "값"));
        rows.add(head);
        int filled = 0;
        for (Element row : properties.select("tr")) {
            Element name = row.selectFirst("> th");
            Element value = row.selectFirst("> td");
            if (name == null) {
                continue;
            }
            Element nameCopy = name.clone();
            nameCopy.select(".property-icon, .icon, svg").remove();
            String key = nameCopy.text().strip();
            if (key.isEmpty()) {
                continue;
            }
            ObjectNode tableRow = block(context, row, "tableRow");
            ArrayNode cells = tableRow.putArray("content");
            cells.add(simpleCell(context, "tableCell", key));
            ObjectNode valueCell = context.generated("tableCell");
            ArrayNode valueContent = valueCell.putArray("content");
            if (value != null) {
                appendMixed(context, value, valueContent);
            }
            cells.add(valueCell);
            rows.add(tableRow);
            filled++;
        }
        return filled == 0 ? null : table;
    }

    private ObjectNode simpleCell(Context context, String type, String text) {
        ObjectNode cell = context.generated(type);
        ObjectNode paragraph = context.generated("paragraph");
        paragraph.putArray("content").add(context.textNode(text));
        cell.putArray("content").add(paragraph);
        return cell;
    }

    /* ── 인라인 ───────────────────────────────────────────── */

    private void appendInlineChildren(Context context, Element element, Marks marks, ArrayNode out) {
        for (Node child : element.childNodes()) {
            appendInline(context, child, marks, out);
        }
        trimInline(out);
    }

    private void appendInline(Context context, Node node, Marks marks, ArrayNode out) {
        if (node instanceof TextNode text) {
            // 노션은 white-space:pre-wrap — 텍스트 안 줄바꿈이 곧 줄바꿈(shift+enter)이다.
            String[] lines = text.getWholeText().split("\n", -1);
            for (int index = 0; index < lines.length; index++) {
                if (index > 0) {
                    out.add(context.generated("hardBreak"));
                }
                if (!lines[index].isEmpty()) {
                    out.add(marks.apply(context.textNode(lines[index]), objectMapper));
                }
            }
            return;
        }
        if (!(node instanceof Element element)) {
            return;
        }
        String tag = element.tagName();
        if (SKIPPED_TAGS.contains(tag)) {
            return;
        }
        switch (tag) {
            case "br" -> out.add(context.generated("hardBreak"));
            case "strong", "b" -> appendInlineChildrenRaw(context, element, marks.with("bold"), out);
            case "em", "i" -> appendInlineChildrenRaw(context, element, marks.with("italic"), out);
            case "del", "s", "strike" -> appendInlineChildrenRaw(context, element, marks.with("strike"), out);
            case "u" -> appendInlineChildrenRaw(context, element, marks.with("underline"), out);
            case "code" -> appendInlineChildrenRaw(context, element, marks.with("code"), out);
            case "mark" -> appendInlineChildrenRaw(context, element, colorMarks(element, marks), out);
            case "a" -> anchor(context, element, marks, out);
            case "img" -> {
                // 인라인 이미지는 이모지·커스텀 아이콘이다. 대체 텍스트만 남긴다.
                String alt = element.attr("alt");
                if (!alt.isBlank() && !element.hasClass("icon")) {
                    out.add(marks.apply(context.textNode(alt), objectMapper));
                }
            }
            case "time" -> out.add(marks.apply(context.textNode(element.text()), objectMapper));
            case "span" -> span(context, element, marks, out);
            // 그 밖의 인라인 요소, 인라인 자리에 온 블록(예: 요약 안 div) — 글자와 안쪽 마크만 살린다
            default -> appendInlineChildrenRaw(context, element, marks, out);
        }
    }

    private void appendInlineChildrenRaw(Context context, Element element, Marks marks, ArrayNode out) {
        for (Node child : element.childNodes()) {
            appendInline(context, child, marks, out);
        }
    }

    private void span(Context context, Element span, Marks marks, ArrayNode out) {
        if (span.hasClass("notion-text-equation-token")) {
            ObjectNode text = context.textNode(tex(span));
            text.putObject("attrs").put("display", DocumentIrMarkdownWriter.DISPLAY_MATH);
            out.add(text);
            return;
        }
        if (span.hasClass("user")) {
            ObjectNode mention = context.generated("mention");
            String label = span.text().strip();
            if (label.startsWith("@")) {
                label = label.substring(1);
            }
            ObjectNode attrs = mention.putObject("attrs");
            attrs.put("label", label);
            attrs.put("mentionType", "user");
            out.add(mention);
            context.issue(MigrationIssueSeverity.INFO, "NOTION_MENTION_REQUIRES_MAPPING", context.path(span));
            return;
        }
        if (span.hasClass("selected-value") || span.hasClass("status-value")) {
            String label = span.text().strip();
            if (!label.isEmpty()) {
                ObjectNode text = context.textNode(label);
                String color = firstMatch(SELECT_COLOR, span.className()).orElse("default");
                text.putObject("attrs").put("statusAppearance", statusAppearance(color));
                out.add(text);
                out.add(context.textNode(" "));
            }
            return;
        }
        if (span.hasClass("icon") || span.hasClass("property-icon")) {
            String icon = span.text().strip();
            if (!icon.isEmpty()) {
                out.add(marks.apply(context.textNode(icon), objectMapper));
            }
            return;
        }
        Marks next = marks;
        String style = span.attr("style").replace(" ", "").toLowerCase(Locale.ROOT);
        if (style.contains("border-bottom:0.05emsolid")) {
            next = next.with("underline");
        }
        appendInlineChildrenRaw(context, span, next, out);
    }

    private void anchor(Context context, Element anchor, Marks marks, ArrayNode out) {
        String href = anchor.attr("href");
        String label = anchor.text().strip();
        if (href.isBlank() || href.startsWith("#")) {
            appendInlineChildrenRaw(context, anchor, marks, out);
            return;
        }
        if (NotionExportPaths.isExternal(href)) {
            if (isSafeHref(href)) {
                appendInlineChildrenRaw(context, anchor, marks.withLink(href), out);
            } else {
                context.issue(MigrationIssueSeverity.WARNING, "NOTION_UNSAFE_LINK_DROPPED", context.path(anchor));
                appendInlineChildrenRaw(context, anchor, marks, out);
            }
            return;
        }
        Optional<String> target = NotionExportPaths.resolveRelative(context.pagePath, href);
        if (target.isEmpty()) {
            appendInlineChildrenRaw(context, anchor, marks, out);
            return;
        }
        String extension = NotionExportPaths.extension(target.get());
        if ("html".equals(extension) || "htm".equals(extension)) {
            Optional<String> pageId = context.request.links().pageIdForPath(target.get());
            if (pageId.isEmpty()) {
                context.issue(MigrationIssueSeverity.WARNING, "NOTION_EXPORT_LINK_UNRESOLVED", context.path(anchor));
                appendInlineChildrenRaw(context, anchor, marks, out);
                return;
            }
            Element copy = anchor.clone();
            copy.select(".icon, img").remove();
            String text = copy.text().strip();
            ObjectNode link = context.generated("pageLink");
            ObjectNode attrs = link.putObject("attrs");
            attrs.put("label", text.isEmpty() ? label : text);
            attrs.putObject("target").put("href", NotionPageReference.tempTarget(pageId.get()));
            out.add(link);
            return;
        }
        ResolvedMigrationAsset asset = context.request.resolvedAssetsByPath().get(target.get());
        if (asset == null) {
            context.issue(MigrationIssueSeverity.ERROR, "NOTION_MEDIA_NOT_COPIED", context.path(anchor));
            appendInlineChildrenRaw(context, anchor, marks, out);
            return;
        }
        context.declare(asset);
        ObjectNode attachment = context.generated("attachment");
        ObjectNode attrs = attachment.putObject("attrs");
        attrs.put("mediaId", asset.mediaId());
        if (!label.isBlank()) {
            attrs.put("label", label);
        }
        out.add(attachment);
    }

    private static Marks colorMarks(Element mark, Marks marks) {
        Optional<String> highlight = firstMatch(HIGHLIGHT, mark.className());
        if (highlight.isEmpty()) {
            return marks;
        }
        String raw = mark.className().replaceAll(".*highlight-([a-z_]+).*", "$1");
        boolean background = raw.endsWith("_background");
        String color = paletteColor(background ? raw.substring(0, raw.length() - "_background".length()) : raw);
        if (color == null) {
            return marks;
        }
        return marks.withColor(background ? "highlight" : "textColor", color);
    }

    /* ── 도구 ─────────────────────────────────────────────── */

    private void flushParagraph(Context context, ArrayNode inline, ArrayNode out) {
        trimInline(inline);
        if (inline.isEmpty()) {
            return;
        }
        ObjectNode paragraph = context.generated("paragraph");
        paragraph.set("content", inline);
        out.add(paragraph);
    }

    /** 문단 앞뒤의 줄바꿈·공백만 있는 노드를 뗀다(HTML 들여쓰기 흔적). */
    private static void trimInline(ArrayNode inline) {
        while (!inline.isEmpty() && isBlankInline(inline.get(0))) {
            inline.remove(0);
        }
        while (!inline.isEmpty() && isBlankInline(inline.get(inline.size() - 1))) {
            inline.remove(inline.size() - 1);
        }
    }

    private static boolean isBlankInline(com.fasterxml.jackson.databind.JsonNode node) {
        String type = node.path("type").asText("");
        return "hardBreak".equals(type) || ("text".equals(type) && node.path("text").asText("").isBlank()
                && !node.has("attrs"));
    }

    private ObjectNode unknown(Context context, Element element, ArrayNode out) {
        String html = element.outerHtml();
        if (html.length() > UNKNOWN_HTML_LIMIT) {
            html = html.substring(0, UNKNOWN_HTML_LIMIT);
        }
        ObjectNode code = block(context, element, "codeBlock");
        code.putObject("attrs").put("language", "html");
        code.putArray("content").add(context.textNode(html));
        context.issue(MigrationIssueSeverity.WARNING, "NOTION_EXPORT_UNKNOWN_ELEMENT", context.path(element));
        out.add(code);
        return code;
    }

    private ObjectNode opaque(Context context, Element element, String sourceType, String code,
                              MigrationIssueSeverity severity) {
        ObjectNode result = block(context, element, "opaque");
        result.putObject("attrs").put("fallbackText", "이관되지 않은 Notion 요소: " + sourceType);
        ObjectNode sourceRef = result.putObject("sourceRef");
        sourceRef.put("provider", "notion");
        sourceRef.put("objectId", element.id().isBlank() ? context.pagePath : element.id());
        sourceRef.put("sourceType", sourceType);
        sourceRef.put("path", context.path(element));
        sourceRef.put("checksum", sha256(element.outerHtml()));
        context.issue(severity, code, context.path(element));
        return result;
    }

    private ObjectNode block(Context context, Element element, String type) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("id", context.idFor(element));
        node.put("type", type);
        return node;
    }

    private static Element wrap(Element element) {
        Element holder = new Element("div");
        holder.appendChild(element.clone());
        return holder;
    }

    private static String tex(Element element) {
        Element annotation = element.selectFirst("annotation[encoding=application/x-tex]");
        if (annotation != null) {
            return annotation.wholeText().strip();
        }
        return element.text().strip();
    }

    private static String captionOf(Element figure, String fallback) {
        Element caption = figure.selectFirst("figcaption");
        String text = NotionHtmlPage.text(caption);
        return text.isBlank() ? (fallback == null ? "" : fallback.strip()) : text;
    }

    private static double columnWidth(String style) {
        if (style == null || style.isBlank()) {
            return 0;
        }
        Matcher ratio = WIDTH_RATIO.matcher(style.strip());
        if (style.contains("calc(") && ratio.find()) {
            return parseDouble(ratio.group(1)) * 100;
        }
        Matcher percent = WIDTH_PERCENT.matcher(style);
        return percent.find() ? parseDouble(percent.group(1)) : 0;
    }

    static String calloutVariant(String color) {
        String base = color.replace("_background", "");
        return switch (base) {
            case "red", "pink" -> "error";
            case "yellow", "orange", "brown" -> "warning";
            case "green" -> "success";
            case "blue" -> "info";
            case "purple" -> "important";
            default -> "note";
        };
    }

    static String statusAppearance(String color) {
        return switch (color) {
            case "green" -> "success";
            case "blue" -> "info";
            case "yellow", "orange", "brown" -> "warning";
            case "red", "pink" -> "danger";
            default -> "neutral";
        };
    }

    /** 노션 색 → wiki-front 팔레트(textColors.ts). 대응이 없으면 null(마크를 만들지 않는다). */
    static String paletteColor(String notion) {
        return switch (notion) {
            case "gray", "red", "orange", "yellow", "green", "blue", "purple" -> notion;
            case "pink" -> "magenta";
            case "brown" -> "orange";
            default -> null;
        };
    }

    private static Optional<String> firstMatch(Pattern pattern, String value) {
        Matcher matcher = pattern.matcher(value == null ? "" : value);
        return matcher.find() ? Optional.of(matcher.group(1)) : Optional.empty();
    }

    private static boolean isSafeHref(String href) {
        try {
            URI uri = new URI(href.trim().replace(" ", "%20"));
            String scheme = uri.getScheme();
            return scheme != null && Set.of("http", "https", "mailto").contains(scheme.toLowerCase(Locale.ROOT));
        } catch (URISyntaxException exception) {
            return false;
        }
    }

    private static int parseInt(String value, int fallback) {
        try {
            return value == null || value.isBlank() ? fallback : Integer.parseInt(value.trim());
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    private static double parseDouble(String value) {
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException exception) {
            return 0;
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /** 인라인 마크 묶음(불변). 바깥 요소가 준 마크를 안쪽 텍스트에 그대로 싣는다. */
    private record Marks(List<ObjectNode> marks) {
        static final Marks NONE = new Marks(List.of());

        Marks with(String type) {
            if (marks.stream().anyMatch(mark -> type.equals(mark.path("type").asText()))) {
                return this;
            }
            ObjectNode mark = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("type", type);
            return append(mark);
        }

        Marks withColor(String type, String color) {
            ObjectNode mark = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("type", type);
            mark.putObject("attrs").put("color", color);
            return append(mark);
        }

        Marks withLink(String href) {
            ObjectNode mark = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("type", "link");
            mark.putObject("attrs").put("href", href);
            return append(mark);
        }

        private Marks append(ObjectNode mark) {
            List<ObjectNode> next = new ArrayList<>(marks);
            next.add(mark);
            return new Marks(List.copyOf(next));
        }

        ObjectNode apply(ObjectNode text, ObjectMapper mapper) {
            if (!marks.isEmpty()) {
                ArrayNode array = text.putArray("marks");
                marks.forEach(mark -> array.add(mark.deepCopy()));
            }
            return text;
        }
    }

    private final class Context {
        private final NotionHtmlNormalizationRequest request;
        private final String pagePath;
        private final ArrayNode assets = objectMapper.createArrayNode();
        private final Map<String, ResolvedMigrationAsset> declared = new HashMap<>();
        private final List<MigrationNormalizationIssue> issues = new ArrayList<>();
        private final Set<String> usedIds = new HashSet<>();
        private int counter;

        private Context(NotionHtmlNormalizationRequest request, String pagePath) {
            this.request = request;
            this.pagePath = pagePath;
        }

        /** 원소의 노션 블록 id(uuid)를 IR id로 — 이미 썼거나 모양이 안 맞으면 순번 id. */
        private String idFor(Element element) {
            String raw = element.id();
            if (!raw.isBlank() && IR_ID.matcher(raw).matches() && usedIds.add(raw)) {
                return raw;
            }
            return next();
        }

        private String uniqueId(String preferred) {
            if (IR_ID.matcher(preferred).matches() && usedIds.add(preferred)) {
                return preferred;
            }
            return next();
        }

        private String next() {
            String id;
            do {
                id = "n" + (++counter);
            } while (!usedIds.add(id));
            return id;
        }

        private ObjectNode generated(String type) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("id", next());
            node.put("type", type);
            return node;
        }

        private ObjectNode textNode(String text) {
            ObjectNode node = generated("text");
            node.put("text", text);
            return node;
        }

        private void declare(ResolvedMigrationAsset asset) {
            if (asset.mediaId() == null || asset.mediaId().isBlank() || asset.role() == null) {
                throw new NotionNormalizationException(NotionNormalizationCode.INVALID_EXPORT_HTML,
                        "/$metadata/resolvedAssets/*");
            }
            ResolvedMigrationAsset previous = declared.putIfAbsent(asset.mediaId(), asset);
            if (previous != null) {
                if (!previous.equals(asset)) {
                    throw new NotionNormalizationException(NotionNormalizationCode.INVALID_EXPORT_HTML,
                            "/$metadata/resolvedAssets/*");
                }
                return;
            }
            ObjectNode node = assets.addObject();
            node.put("mediaId", asset.mediaId());
            if (asset.sourceExternalId() != null) {
                node.put("sourceExternalId", asset.sourceExternalId());
            }
            node.put("filename", asset.filename());
            node.put("contentType", asset.contentType());
            node.put("sizeBytes", asset.sizeBytes());
            node.put("checksum", asset.checksum());
            node.put("role", asset.role().documentIrValue());
        }

        /** 이슈 경로 — 본문 없이 페이지 경로 + 노션 블록 id(있으면) 또는 태그. */
        private String path(Element element) {
            String id = element.id();
            return "/" + pagePath + "#" + (id.isBlank() ? element.tagName() : id);
        }

        private void issue(MigrationIssueSeverity severity, String code, String path) {
            issues.add(new MigrationNormalizationIssue(severity, code, path));
        }
    }
}
