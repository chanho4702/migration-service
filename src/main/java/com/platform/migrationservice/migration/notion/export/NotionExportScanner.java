package com.platform.migrationservice.migration.notion.export;

import com.platform.migrationservice.migration.model.MigrationIssueSeverity;
import com.platform.migrationservice.migration.normalization.MigrationNormalizationIssue;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

import static com.platform.migrationservice.migration.notion.export.NotionExportErrorCode.ARCHIVE_LIMIT_EXCEEDED;
import static com.platform.migrationservice.migration.notion.export.NotionExportErrorCode.NESTED_ARCHIVE;
import static com.platform.migrationservice.migration.notion.export.NotionExportErrorCode.NOT_A_NOTION_EXPORT;
import static com.platform.migrationservice.migration.notion.export.NotionExportErrorCode.UNSUPPORTED_EXPORT_FORMAT;

/**
 * 노션 HTML 내보내기의 발견 단계 — 중앙 디렉터리만 훑어 가상 트리 색인을 채우고, 페이지를 부모와
 * 함께 흘려 보낸다. 페이지 본문은 읽지 않는다(사이트맵 {@code index.html} 하나만 예외).
 *
 * <h2>두 번 훑는 이유</h2>
 * 부모 HTML이 자식보다 뒤 파트에 있을 수 있어, 한 번에 훑으면서 부모 id를 확정할 수 없다. 1차
 * {@link #scan}이 색인을 채우고, 2차 {@link #forEachPage}가 색인을 조회해 부모를 붙여 흘려 보낸다.
 * 중앙 디렉터리는 엔트리당 수십 바이트라(2TB 내보내기에서도 수백 MB) 두 번 읽어도 싸고, 덕분에
 * 경로 문자열을 힙에 모아 둘 필요가 없다.
 *
 * <h2>계층 규칙</h2>
 * 노션 HTML 내보내기는 페이지 {@code 제목 <id>.html} 옆에 같은 이름의 폴더 {@code 제목 <id>/}를 두고
 * 하위 페이지와 첨부를 그 안에 넣는다. 그래서 부모 = "내 폴더 이름 + .html"인 페이지다. 그 HTML이
 * 없으면(부분 내보내기) 한 단계씩 올라가 찾고, 끝내 없으면 루트로 두고 이슈를 남긴다. 루트
 * {@code index.html}(사이트맵)이 중첩 목록으로 부모를 알려 주면 그것이 디렉터리보다 우선한다.
 */
public final class NotionExportScanner {

    public static final int ISSUE_SAMPLE_LIMIT = 200;
    static final String SITEMAP_NAME = "index.html";

    /**
     * 1차 훑기. 포맷이 HTML 내보내기가 아니면 {@link NotionExportException}으로 거부한다 —
     * Markdown &amp; CSV는 결정 D-08로 "HTML로 다시 내보내세요".
     */
    public NotionExportScanSummary scan(NotionArchive archive, NotionExportIndex index) throws IOException {
        Counters counters = new Counters();
        try {
            archive.forEachEntry(entry -> {
                if (entry.directory()) {
                    return;
                }
                String path = NotionExportPaths.normalizeEntryName(entry.name());
                counters.entries++;
                counters.declaredBytes += entry.locator().size();
                if (counters.declaredBytes > archive.limits().maxTotalBytes()) {
                    throw new NotionExportException(ARCHIVE_LIMIT_EXCEEDED,
                            "declared total exceeds " + archive.limits().maxTotalBytes());
                }
                if (entry.nameFallback()) {
                    counters.issue(MigrationIssueSeverity.WARNING, "ARCHIVE_NAME_ENCODING", path);
                }
                switch (NotionExportPaths.extension(path)) {
                    case "html", "htm" -> {
                        if (isSitemap(path)) {
                            if (counters.sitemap == null || depth(path) < depth(counters.sitemapPath)) {
                                counters.sitemap = entry.locator();
                                counters.sitemapPath = path;
                            }
                            return;
                        }
                        PageKey key = pageKey(path);
                        if (index.putPage(path, key.id(), key.synthetic(), entry.locator())) {
                            counters.pages++;
                            if (key.synthetic()) {
                                counters.issue(MigrationIssueSeverity.WARNING, "NOTION_EXPORT_ID_MISSING", path);
                            }
                        } else {
                            counters.issue(MigrationIssueSeverity.WARNING, "ARCHIVE_DUPLICATE_PATH", path);
                        }
                    }
                    case "md" -> counters.markdown++;
                    case "csv" -> {
                        counters.csv++;
                        putAsset(index, counters, path, entry.locator());
                    }
                    case "zip" -> counters.nestedZip++;
                    default -> putAsset(index, counters, path, entry.locator());
                }
            });
        } catch (UncheckedIOException exception) {
            throw exception.getCause();
        }
        // 원장 색인은 배치로 넣어 중복을 끝에서야 안다 — 수는 색인이 센 값이 정본이다.
        index.flush();
        counters.pages = index.pageCount();
        counters.assets = index.assetCount();
        if (index.duplicates() > 0) {
            counters.issue(MigrationIssueSeverity.WARNING, "ARCHIVE_DUPLICATE_PATH", "/duplicates/" + index.duplicates());
        }

        if (counters.pages == 0) {
            if (counters.markdown > 0) {
                throw new NotionExportException(UNSUPPORTED_EXPORT_FORMAT,
                        "markdown " + counters.markdown + ", csv " + counters.csv);
            }
            if (counters.nestedZip > 0) {
                throw new NotionExportException(NESTED_ARCHIVE, "nested zip entries " + counters.nestedZip);
            }
            throw new NotionExportException(NOT_A_NOTION_EXPORT, "no html pages");
        }
        if (counters.markdown > counters.pages) {
            // HTML 내보내기에는 .md가 없다. 섞여 있으면 Markdown 내보내기에 HTML 첨부가 끼어 있는 쪽이다.
            throw new NotionExportException(UNSUPPORTED_EXPORT_FORMAT,
                    "markdown " + counters.markdown + " > html " + counters.pages);
        }
        if (counters.markdown > 0) {
            counters.issue(MigrationIssueSeverity.WARNING, "NOTION_EXPORT_MARKDOWN_IGNORED",
                    "/markdown/" + counters.markdown);
        }
        if (counters.nestedZip > 0) {
            counters.issue(MigrationIssueSeverity.WARNING, "NOTION_EXPORT_NESTED_ZIP_IGNORED",
                    "/zip/" + counters.nestedZip);
        }
        boolean sitemap = false;
        if (counters.sitemap != null) {
            sitemap = applySitemap(archive, index, counters, counters.sitemapPath, counters.sitemap);
            index.flush();
        }
        return new NotionExportScanSummary(archive.partCount(), counters.entries, counters.pages,
                counters.assets, counters.declaredBytes, sitemap, List.copyOf(counters.issues), counters.issueTotal);
    }

    /**
     * 2차 훑기 — 페이지마다 부모를 붙여 흘려 보낸다. {@link #scan}이 같은 색인을 채운 뒤에만 부른다.
     * 파트 간 중복 경로의 뒷 사본은 건너뛴다(색인의 좌표와 다르다).
     */
    public void forEachPage(NotionArchive archive, NotionExportIndex index,
                            Consumer<NotionExportPageRef> consumer) throws IOException {
        // 페이지마다 색인을 따로 묻지 않고 1,000건씩 묶어 한 번에 묻는다(원장 색인이면 질의 1회).
        // 중앙 디렉터리 순서는 그대로 흘린다 — 발견 커서("흘린 수")가 그 순서에 기댄다.
        List<String[]> chunk = new ArrayList<>(PAGE_CHUNK);
        List<ZipEntryLocator> locators = new ArrayList<>(PAGE_CHUNK);
        try {
            archive.forEachEntry(entry -> {
                if (entry.directory()) {
                    return;
                }
                String path = NotionExportPaths.normalizeEntryName(entry.name());
                String extension = NotionExportPaths.extension(path);
                if (!("html".equals(extension) || "htm".equals(extension)) || isSitemap(path)) {
                    return;
                }
                chunk.add(new String[]{path});
                locators.add(entry.locator());
                if (chunk.size() >= PAGE_CHUNK) {
                    emit(index, chunk, locators, consumer);
                }
            });
        } catch (UncheckedIOException exception) {
            throw exception.getCause();
        }
        if (!chunk.isEmpty()) {
            emit(index, chunk, locators, consumer);
        }
    }

    static final int PAGE_CHUNK = 1_000;

    private static void emit(NotionExportIndex index, List<String[]> chunk, List<ZipEntryLocator> locators,
                             Consumer<NotionExportPageRef> consumer) {
        Set<String> wanted = new LinkedHashSet<>();
        for (String[] row : chunk) {
            String path = row[0];
            wanted.add(path);
            String directory = NotionExportPaths.parent(path);
            while (!directory.isEmpty()) {
                wanted.add(directory + ".html");
                directory = NotionExportPaths.parent(directory);
            }
        }
        Map<String, NotionExportIndex.PageEntry> known = index.pages(wanted);
        NotionExportIndex lookup = new MapBackedLookup(known);
        for (int i = 0; i < chunk.size(); i++) {
            String path = chunk.get(i)[0];
            NotionExportIndex.PageEntry page = known.get(path);
            // 파트 간 중복 경로의 뒷 사본은 건너뛴다(색인의 좌표와 다르다)
            if (page == null || !page.locator().equals(locators.get(i))) {
                continue;
            }
            ParentLookup parent = parentOf(lookup, path, page);
            consumer.accept(new NotionExportPageRef(path, page.pageId(), page.syntheticId(),
                    NotionExportIds.titleFromName(NotionExportPaths.fileName(path)),
                    parent.parentId(), depth(path), page.locator()));
        }
        chunk.clear();
        locators.clear();
    }

    /** 미리 받아 둔 페이지 맵으로 {@link #parentOf}를 돌리는 읽기 전용 색인. */
    private record MapBackedLookup(Map<String, NotionExportIndex.PageEntry> known) implements NotionExportIndex {
        @Override
        public boolean putPage(String path, String pageId, boolean syntheticId, ZipEntryLocator locator) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean putAsset(String path, ZipEntryLocator locator) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<PageEntry> page(String path) {
            return Optional.ofNullable(known.get(path));
        }

        @Override
        public Optional<ZipEntryLocator> asset(String path) {
            return Optional.empty();
        }

        @Override
        public void setSitemapParent(String childPath, String parentPageId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long pageCount() {
            return known.size();
        }

        @Override
        public long assetCount() {
            return 0;
        }
    }

    /** 부모 id. 사이트맵 &gt; "폴더 이름 + .html" &gt; 위로 올라가며 &gt; 루트. */
    public static ParentLookup parentOf(NotionExportIndex index, String path, NotionExportIndex.PageEntry page) {
        if (page.sitemapParentId() != null) {
            return new ParentLookup(page.sitemapParentId(), false);
        }
        String directory = NotionExportPaths.parent(path);
        boolean climbed = false;
        while (!directory.isEmpty()) {
            Optional<NotionExportIndex.PageEntry> owner = index.page(directory + ".html");
            if (owner.isPresent()) {
                return new ParentLookup(owner.get().pageId(), climbed);
            }
            climbed = true;
            directory = NotionExportPaths.parent(directory);
        }
        return new ParentLookup(null, climbed && NotionExportPaths.parent(path).contains("/"));
    }

    /** @param ancestorMissing 폴더 주인 HTML을 못 찾아 위로 올라갔다(부분 내보내기 의심) */
    public record ParentLookup(String parentId, boolean ancestorMissing) {
    }

    /** 파일명 id 후보, 없으면 경로에서 만든 결정적 합성 UUID(v3). */
    static PageKey pageKey(String path) {
        Optional<String> candidate = NotionExportIds.fromName(NotionExportPaths.fileName(path));
        if (candidate.isPresent()) {
            return new PageKey(candidate.get(), false);
        }
        String synthetic = UUID.nameUUIDFromBytes(("notion-export-path:" + path).getBytes(StandardCharsets.UTF_8))
                .toString();
        return new PageKey(synthetic, true);
    }

    record PageKey(String id, boolean synthetic) {
    }

    /** 사이트맵 = 이름이 index.html이고, 페이지 폴더(32hex 이름) 안이 아닌 것. */
    private static boolean isSitemap(String path) {
        if (!SITEMAP_NAME.equalsIgnoreCase(NotionExportPaths.fileName(path))) {
            return false;
        }
        String directory = NotionExportPaths.parent(path);
        while (!directory.isEmpty()) {
            if (NotionExportIds.fromName(NotionExportPaths.fileName(directory)).isPresent()) {
                return false;
            }
            directory = NotionExportPaths.parent(directory);
        }
        return true;
    }

    private static int depth(String path) {
        int depth = 0;
        for (int index = 0; index < path.length(); index++) {
            if (path.charAt(index) == '/') {
                depth++;
            }
        }
        return depth;
    }

    private static void putAsset(NotionExportIndex index, Counters counters, String path, ZipEntryLocator locator) {
        if (index.putAsset(path, locator)) {
            counters.assets++;
        } else {
            counters.issue(MigrationIssueSeverity.WARNING, "ARCHIVE_DUPLICATE_PATH", path);
        }
    }

    /**
     * 사이트맵의 중첩 목록({@code li > a} 안의 {@code ul > li > a})에서 부모를 읽어 색인에 반영한다.
     * 평평한 목록이면 반영할 것이 없다 — 디렉터리 규칙이 그대로 쓰인다.
     */
    private boolean applySitemap(NotionArchive archive, NotionExportIndex index, Counters counters,
                                 String sitemapPath, ZipEntryLocator locator) throws IOException {
        if (locator.size() > archive.limits().maxHtmlBytes()) {
            counters.issue(MigrationIssueSeverity.WARNING, "NOTION_EXPORT_SITEMAP_TOO_LARGE", sitemapPath);
            return false;
        }
        Document document;
        try (InputStream input = archive.open(locator)) {
            document = Jsoup.parse(input, StandardCharsets.UTF_8.name(), "");
        }
        Map<Element, String> candidates = new HashMap<>();
        for (Element item : document.select("li")) {
            Element anchor = item.selectFirst("> a[href], > span > a[href], > div > a[href]");
            if (anchor == null) {
                continue;
            }
            NotionExportPaths.resolveRelative(sitemapPath, anchor.attr("href"))
                    .ifPresent(target -> candidates.put(item, target));
        }
        // 링크 대상이 실제 페이지인지 한 번에 확인한다(원장 색인이면 질의 몇 번)
        Map<String, NotionExportIndex.PageEntry> known = new HashMap<>();
        List<String> targets = new ArrayList<>(new LinkedHashSet<>(candidates.values()));
        for (int from = 0; from < targets.size(); from += PAGE_CHUNK) {
            known.putAll(index.pages(targets.subList(from, Math.min(targets.size(), from + PAGE_CHUNK))));
        }
        Map<Element, String> pageByItem = new HashMap<>();
        candidates.forEach((item, target) -> {
            if (known.containsKey(target)) {
                pageByItem.put(item, target);
            }
        });
        int applied = 0;
        for (Map.Entry<Element, String> child : pageByItem.entrySet()) {
            Element ancestor = child.getKey().parent();
            while (ancestor != null && !pageByItem.containsKey(ancestor)) {
                ancestor = ancestor.parent();
            }
            if (ancestor == null) {
                continue;
            }
            NotionExportIndex.PageEntry parent = known.get(pageByItem.get(ancestor));
            if (parent != null) {
                index.setSitemapParent(child.getValue(), parent.pageId());
                applied++;
            }
        }
        if (pageByItem.isEmpty()) {
            counters.issue(MigrationIssueSeverity.INFO, "NOTION_EXPORT_SITEMAP_EMPTY", sitemapPath);
        }
        return applied > 0 || !pageByItem.isEmpty();
    }

    private static final class Counters {
        private long entries;
        private long pages;
        private long assets;
        private long markdown;
        private long csv;
        private long nestedZip;
        private long declaredBytes;
        private ZipEntryLocator sitemap;
        private String sitemapPath;
        private final List<MigrationNormalizationIssue> issues = new ArrayList<>();
        private long issueTotal;

        private void issue(MigrationIssueSeverity severity, String code, String path) {
            issueTotal++;
            if (issues.size() < ISSUE_SAMPLE_LIMIT) {
                issues.add(new MigrationNormalizationIssue(severity, code, path));
            }
        }
    }
}
