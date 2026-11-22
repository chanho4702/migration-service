package com.platform.migrationservice.migration.notion.export.html;

import com.platform.migrationservice.migration.notion.NotionNormalizationCode;
import com.platform.migrationservice.migration.notion.NotionNormalizationException;
import com.platform.migrationservice.migration.notion.export.NotionExportIds;
import com.platform.migrationservice.migration.notion.export.NotionExportPaths;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 파싱된 노션 내보내기 페이지 HTML 한 장.
 *
 * <p>정규화는 두 단계다: (1) {@link #parse}로 읽고 {@link #assetReferences()}로 첨부 경로를 뽑아
 * 엔진이 전송, (2) 전송 결과를 들고 {@link NotionHtmlPageNormalizer#normalize}. 문서를 두 번 파싱하지
 * 않으려고 이 객체가 DOM을 들고 있다 — 페이지 하나 분량이고 {@code maxBytes}로 막혀 있다.</p>
 *
 * <h2>노션 HTML 내보내기의 뼈대(실물 구조 근거, 픽스처 {@code fixtures/migration/notion/export/})</h2>
 * <pre>
 * &lt;article id="페이지-uuid" class="page sans"&gt;
 *   &lt;header&gt; h1.page-title · table.properties(DB 행 속성) · img.page-cover-image &lt;/header&gt;
 *   &lt;div class="page-body"&gt; 블록들 &lt;/div&gt;
 *   table.collection-content (데이터베이스 페이지일 때 page-body 밖)
 * &lt;/article&gt;
 * </pre>
 */
public final class NotionHtmlPage {

    private final Document document;
    private final String path;
    private final String articleId;
    private final String title;

    private NotionHtmlPage(Document document, String path, String articleId, String title) {
        this.document = document;
        this.path = path;
        this.articleId = articleId;
        this.title = title;
    }

    /**
     * @param input    페이지 HTML 스트림(닫지 않는다)
     * @param path     정본 아카이브 경로 — 상대 링크 해석의 기준
     * @param maxBytes DOM으로 올릴 상한
     */
    public static NotionHtmlPage parse(InputStream input, String path, long maxBytes) throws IOException {
        Document document;
        try {
            document = Jsoup.parse(new LimitedInputStream(input, maxBytes), StandardCharsets.UTF_8.name(), "");
        } catch (LimitExceeded exception) {
            throw new NotionNormalizationException(NotionNormalizationCode.INVALID_EXPORT_HTML, "/" + path);
        } catch (java.io.UncheckedIOException exception) {
            if (exception.getCause() instanceof LimitExceeded) {
                throw new NotionNormalizationException(NotionNormalizationCode.INVALID_EXPORT_HTML, "/" + path);
            }
            throw exception.getCause();
        }
        Element article = document.selectFirst("article");
        String articleId = article == null ? null : NotionExportIds.canonical(article.id()).orElse(null);
        if (article == null && document.selectFirst(".page-body") == null) {
            throw new NotionNormalizationException(NotionNormalizationCode.INVALID_EXPORT_HTML, "/" + path);
        }
        String title = text(document.selectFirst("header .page-title"));
        if (title.isBlank()) {
            title = document.title().strip();
        }
        return new NotionHtmlPage(document, path, articleId, title);
    }

    public String path() {
        return path;
    }

    /** {@code <article id>}의 정본 UUID. 노션이 페이지 블록 id를 싣는 자리라 파일명 후보보다 우선한다. */
    public Optional<String> articleId() {
        return Optional.ofNullable(articleId);
    }

    public String title() {
        return title;
    }

    /** 데이터베이스 페이지인가(행 표가 있다). */
    public boolean isDatabase() {
        return document.selectFirst("table.collection-content") != null;
    }

    Document document() {
        return document;
    }

    /** 이 페이지가 참조하는 아카이브 안 파일들(페이지 HTML 제외), 문서 순서·중복 제거. */
    public List<NotionHtmlAssetRef> assetReferences() {
        Map<String, NotionHtmlAssetRef> refs = new LinkedHashMap<>();
        for (Element element : document.select("img[src], a[href], source[src], video[src], audio[src], embed[src]")) {
            boolean image = "img".equals(element.tagName());
            String raw = element.hasAttr("src") ? element.attr("src") : element.attr("href");
            Optional<String> target = NotionExportPaths.resolveRelative(path, raw);
            if (target.isEmpty()) {
                continue;
            }
            String extension = NotionExportPaths.extension(target.get());
            if ("html".equals(extension) || "htm".equals(extension)) {
                continue;
            }
            String label = image ? element.attr("alt") : text(element);
            refs.merge(target.get(), new NotionHtmlAssetRef(target.get(), image, label),
                    (left, right) -> left.image() || !right.image() ? left
                            : new NotionHtmlAssetRef(left.path(), true, left.label()));
        }
        return new ArrayList<>(refs.values());
    }

    static String text(Element element) {
        return element == null ? "" : element.text().strip();
    }

    private static final class LimitExceeded extends IOException {
    }

    /** 상한을 넘는 순간 끊는다 — jsoup은 끝까지 읽어 DOM을 만들기 때문에 미리 막아야 한다. */
    private static final class LimitedInputStream extends FilterInputStream {
        private final long limit;
        private long read;

        private LimitedInputStream(InputStream in, long limit) {
            super(in);
            this.limit = limit;
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0 && ++read > limit) {
                throw new LimitExceeded();
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int count = super.read(buffer, offset, length);
            if (count > 0) {
                read += count;
                if (read > limit) {
                    throw new LimitExceeded();
                }
            }
            return count;
        }

        @Override
        public void close() {
            // 호출자가 닫는다
        }
    }
}
