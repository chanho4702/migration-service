package com.platform.migrationservice.migration.notion.export;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.function.Consumer;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 테스트 전용 합성 노션 HTML 내보내기(기획 W0 {@code SyntheticNotionExport}). 리포에 큰 파일을 커밋하지
 * 않으려고 테스트 안에서 @TempDir에 만든다. 같은 시드면 같은 바이트다.
 *
 * <p>구조는 실제 노션 HTML 내보내기를 따른다: {@code 제목 <32hex>.html} 옆에 같은 이름 폴더, 그 안에
 * 하위 페이지·첨부. 데이터베이스는 collection-content 표 + 행 페이지 폴더, 행 페이지는 header
 * table.properties. 엔트리를 파트에 <b>라운드로빈</b>으로 나눠서 부모 HTML과 자식·첨부가 서로 다른
 * 파트에 놓이게 한다(폴더가 파트 경계에 걸치는 경우).</p>
 *
 * <p>메모리: 페이지 본문을 만들어 바로 zip에 쓰고 버린다. 기대값(id·부모)은 {@code recordExpectations}가
 * 켜졌을 때만 모은다 — 10만 페이지 규모 테스트는 끈다.</p>
 */
public final class SyntheticNotionExport {

    private final long seed;
    private int pages = 20;
    private int fanout = 4;
    private int databases = 1;
    private int rowsPerDatabase = 3;
    private int attachmentsPerPage = 1;
    private int attachmentBytes = 256;
    private int parts = 3;
    private boolean sitemap = true;
    private boolean deflate = true;
    private boolean recordExpectations = true;
    private String rootFolder = "";

    private SyntheticNotionExport(long seed) {
        this.seed = seed;
    }

    public static SyntheticNotionExport seed(long seed) {
        return new SyntheticNotionExport(seed);
    }

    public SyntheticNotionExport pages(int value) { this.pages = value; return this; }
    public SyntheticNotionExport fanout(int value) { this.fanout = value; return this; }
    public SyntheticNotionExport databases(int value) { this.databases = value; return this; }
    public SyntheticNotionExport rowsPerDatabase(int value) { this.rowsPerDatabase = value; return this; }
    public SyntheticNotionExport attachmentsPerPage(int value) { this.attachmentsPerPage = value; return this; }
    public SyntheticNotionExport attachmentBytes(int value) { this.attachmentBytes = value; return this; }
    public SyntheticNotionExport parts(int value) { this.parts = value; return this; }
    public SyntheticNotionExport sitemap(boolean value) { this.sitemap = value; return this; }
    public SyntheticNotionExport deflate(boolean value) { this.deflate = value; return this; }
    public SyntheticNotionExport recordExpectations(boolean value) { this.recordExpectations = value; return this; }
    /** 모든 엔트리를 감싸는 최상위 폴더(일부 내보내기 도구가 이렇게 준다). */
    public SyntheticNotionExport rootFolder(String value) { this.rootFolder = value; return this; }

    /** 기대값: 페이지 경로 → (id, 부모 id), 첨부 경로 → sha256. */
    public record Expected(Map<String, String[]> pages, Map<String, String> assets, List<Path> partFiles,
                           long pageCount, long assetCount) {
    }

    public Expected write(Path directory) throws IOException {
        List<Path> files = new ArrayList<>();
        List<ZipOutputStream> outputs = new ArrayList<>();
        for (int index = 1; index <= parts; index++) {
            Path file = directory.resolve("Export-synthetic-Part-" + index + ".zip");
            files.add(file);
            ZipOutputStream zip = new ZipOutputStream(
                    new java.io.BufferedOutputStream(Files.newOutputStream(file), 1 << 20), StandardCharsets.UTF_8);
            zip.setLevel(1);
            outputs.add(zip);
        }
        Writer writer = new Writer(outputs);
        try {
            SplittableRandom random = new SplittableRandom(seed);
            StringBuilder sitemapBody = new StringBuilder();
            List<String[]> roots = new ArrayList<>();
            // 페이지 트리: 너비 우선 큐 — 대기 중인 노드만 들고 있다.
            int created = 0;
            ArrayListStack stack = new ArrayListStack();
            int rootCount = Math.max(1, Math.min(fanout, pages));
            for (int index = 0; index < rootCount && created < pages; index++) {
                stack.push(new Node(id(random), "문서 " + created, rootFolder, null, 0));
                created++;
            }
            while (!stack.isEmpty()) {
                Node node = stack.pop();
                List<Node> children = new ArrayList<>();
                int wanted = Math.min(fanout, pages - created);
                for (int index = 0; index < wanted; index++) {
                    children.add(new Node(id(random), "문서 " + created, node.childFolder(), node.id(), node.depth() + 1));
                    created++;
                }
                writePage(writer, random, node, children);
                if (node.parentId() == null) {
                    roots.add(new String[]{node.pagePath(), node.title()});
                }
                // 너비 우선 — 깊이가 log(fanout) 수준이라 경로가 실물처럼 짧다
                children.forEach(stack::push);
            }
            for (int db = 0; db < databases; db++) {
                Node database = new Node(id(random), "데이터베이스 " + db, rootFolder, null, 0);
                writeDatabase(writer, random, database);
                roots.add(new String[]{database.pagePath(), database.title()});
            }
            if (sitemap) {
                sitemapBody.append("<html><head><meta charset=\"utf-8\"/><title>Export</title></head><body>")
                        .append("<article class=\"page sans\"><header><h1 class=\"page-title\">Export</h1></header>")
                        .append("<div class=\"page-body\"><ul>");
                for (String[] root : roots) {
                    sitemapBody.append("<li><a href=\"").append(href(root[0], rootFolder)).append("\">")
                            .append(root[1]).append("</a></li>");
                }
                sitemapBody.append("</ul></div></article></body></html>");
                writer.entry(join(rootFolder, "index.html"), sitemapBody.toString().getBytes(StandardCharsets.UTF_8));
            }
        } finally {
            for (ZipOutputStream output : outputs) {
                output.close();
            }
        }
        return new Expected(writer.expectedPages, writer.expectedAssets, files, writer.pageCount, writer.assetCount);
    }

    private void writePage(Writer writer, SplittableRandom random, Node node, List<Node> children) throws IOException {
        StringBuilder body = new StringBuilder(512);
        body.append(head(node));
        body.append("<div class=\"page-body\">");
        body.append("<p id=\"").append(id(random)).append("\" class=\"\">본문 ").append(escape(node.title())).append("</p>");
        body.append("<ul id=\"").append(id(random)).append("\" class=\"toggle\"><li><details open=\"\"><summary>접힌 내용</summary>")
                .append("<p id=\"").append(id(random)).append("\" class=\"\">숨김</p></details></li></ul>");
        body.append("<figure class=\"block-color-blue_background callout\" id=\"").append(id(random))
                .append("\"><div style=\"font-size:1.5em\"><span class=\"icon\">💡</span></div><div style=\"width:100%\">안내</div></figure>");
        body.append("<div id=\"").append(id(random)).append("\" class=\"column-list\"><div style=\"width:50%\" class=\"column\">")
                .append("<p class=\"\">왼쪽</p></div><div style=\"width:50%\" class=\"column\"><p class=\"\">오른쪽</p></div></div>");
        for (int index = 0; index < attachmentsPerPage; index++) {
            String name = "file-" + index + ".bin";
            String path = join(node.folder(), node.stem()) + "/" + name;
            byte[] bytes = new byte[attachmentBytes];
            random.nextBytes(bytes);
            writer.asset(path, bytes);
            body.append("<figure id=\"").append(id(random)).append("\"><div class=\"source\"><a href=\"")
                    .append(href(path, node.folder())).append("\">").append(name).append("</a></div></figure>");
        }
        for (Node child : children) {
            body.append("<figure id=\"").append(id(random)).append("\" class=\"link-to-page\"><a href=\"")
                    .append(href(child.pagePath(), node.folder())).append("\">").append(escape(child.title()))
                    .append("</a></figure>");
        }
        body.append("</div></article></body></html>");
        writer.page(node, body.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void writeDatabase(Writer writer, SplittableRandom random, Node database) throws IOException {
        StringBuilder body = new StringBuilder(1024);
        body.append(head(database)).append("<div class=\"page-body\"></div><table class=\"collection-content\"><thead><tr>")
                .append("<th>이름</th><th>상태</th></tr></thead><tbody>");
        List<Node> rows = new ArrayList<>();
        for (int index = 0; index < rowsPerDatabase; index++) {
            rows.add(new Node(id(random), "행 " + index, database.childFolder(), database.id(), 1));
        }
        for (Node row : rows) {
            body.append("<tr id=\"").append(row.id()).append("\"><td class=\"cell-title\"><a href=\"")
                    .append(href(row.pagePath(), database.folder())).append("\">").append(row.title())
                    .append("</a></td><td><span class=\"status-value select-value-color-green\">완료</span></td></tr>");
        }
        body.append("</tbody></table></article></body></html>");
        writer.page(database, body.toString().getBytes(StandardCharsets.UTF_8));
        for (Node row : rows) {
            String html = "<html><head><meta charset=\"utf-8\"/><title>" + row.title() + "</title></head><body>"
                    + "<article id=\"" + row.id() + "\" class=\"page sans\"><header><h1 class=\"page-title\">"
                    + row.title() + "</h1><table class=\"properties\"><tbody><tr class=\"property-row property-row-status\">"
                    + "<th>상태</th><td><span class=\"status-value select-value-color-green\">완료</span></td></tr>"
                    + "</tbody></table></header><div class=\"page-body\"><p class=\"\">행 본문</p></div></article></body></html>";
            writer.page(row, html.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String head(Node node) {
        return "<html><head><meta http-equiv=\"Content-Type\" content=\"text/html; charset=utf-8\"/><title>"
                + escape(node.title()) + "</title></head><body><article id=\"" + node.id()
                + "\" class=\"page sans\"><header><h1 class=\"page-title\">" + escape(node.title())
                + "</h1><p class=\"page-description\"></p></header>";
    }

    /** 페이지 HTML이 있는 폴더 기준 상대 링크(퍼센트 인코딩 — 노션이 그렇게 쓴다). */
    private static String href(String targetPath, String fromFolder) {
        String relative = fromFolder.isEmpty() ? targetPath : targetPath.substring(fromFolder.length() + 1);
        StringBuilder out = new StringBuilder();
        for (byte b : relative.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '/' || c == '.'
                    || c == '-' || c == '_') {
                out.append((char) c);
            } else {
                out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 15, 16)));
            }
        }
        return out.toString();
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;");
    }

    static String join(String folder, String name) {
        return folder.isEmpty() ? name : folder + "/" + name;
    }

    private static String id(SplittableRandom random) {
        long high = random.nextLong();
        long low = random.nextLong();
        return new java.util.UUID(high, low).toString();
    }

    record Node(String id, String title, String folder, String parentId, int depth) {
        String stem() {
            return title + " " + id.replace("-", "");
        }

        String pagePath() {
            return join(folder, stem() + ".html");
        }

        /** 이 페이지의 자식·첨부가 들어가는 폴더. */
        String childFolder() {
            return join(folder, stem());
        }
    }

    /** 너비 우선 큐 — 자식 노드의 폴더는 부모의 childFolder다. */
    private static final class ArrayListStack {
        private final java.util.ArrayDeque<Node> items = new java.util.ArrayDeque<>();

        void push(Node node) {
            items.addLast(node);
        }

        Node pop() {
            return items.removeFirst();
        }

        boolean isEmpty() {
            return items.isEmpty();
        }
    }

    private final class Writer {
        private final List<ZipOutputStream> outputs;
        private final Map<String, String[]> expectedPages = new LinkedHashMap<>();
        private final Map<String, String> expectedAssets = new LinkedHashMap<>();
        private long next;
        private long pageCount;
        private long assetCount;

        private Writer(List<ZipOutputStream> outputs) {
            this.outputs = outputs;
        }

        void page(Node node, byte[] html) throws IOException {
            entry(node.pagePath(), html);
            pageCount++;
            if (recordExpectations) {
                expectedPages.put(node.pagePath(), new String[]{node.id(), node.parentId()});
            }
        }

        void asset(String path, byte[] bytes) throws IOException {
            entry(path, bytes);
            assetCount++;
            if (recordExpectations) {
                expectedAssets.put(path, sha256(bytes));
            }
        }

        void entry(String path, byte[] bytes) throws IOException {
            ZipOutputStream zip = outputs.get((int) (next++ % outputs.size()));
            ZipEntry entry = new ZipEntry(path);
            if (!deflate) {
                CRC32 crc = new CRC32();
                crc.update(bytes);
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(bytes.length);
                entry.setCompressedSize(bytes.length);
                entry.setCrc(crc.getValue());
            }
            zip.putNextEntry(entry);
            zip.write(bytes);
            zip.closeEntry();
        }
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /** 임의 엔트리 몇 개로 zip 한 파일을 만든다(악성·포맷 테스트용). */
    public static Path zip(Path file, Consumer<ZipOutputStream> body) throws IOException {
        try (OutputStream out = Files.newOutputStream(file);
             ZipOutputStream zip = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
            body.accept(zip);
        }
        return file;
    }
}
