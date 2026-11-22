package com.platform.migrationservice.fixture.synthetic;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.SplittableRandom;
import java.util.zip.ZipOutputStream;

/**
 * 생성형 노션 워크스페이스 내보내기(HTML, 멀티파트 zip — W0). 페이지는 {@code 제목 <32hex>.html}, 하위
 * 페이지는 같은 이름의 폴더 아래, DB는 표 HTML + 행 페이지 폴더, 첨부는 페이지 폴더 안의 파일이다.
 * 엔트리를 순서대로 여러 파트에 나눠 담아 **파트 경계에 걸친 폴더**가 생긴다(AC-7.1). markdown=true면
 * Markdown & CSV 내보내기 모양을 만든다(거부 경로 테스트, AC-7.2).
 *
 * <p>파일명 접미사 32hex·파트 분할 규칙은 공식 계약이 아니다(R-12) — 이 생성기는 규모·경로 검증용이다.
 */
public final class SyntheticNotionExport {

    public record Spec(long seed, int pages, int databases, int rowsPerDatabase, int attachmentsPerPage,
                       long attachmentSize, int parts, boolean markdown) {

        public static Spec small(long seed) {
            return new Spec(seed, 12, 1, 3, 1, 2_048, 3, false);
        }
    }

    public record Summary(List<Path> parts, int pages, int databases, int attachments) {
    }

    private record Entry(String name, byte[] text, long blobSeed, long blobSize) {
    }

    private SyntheticNotionExport() {
    }

    public static Summary write(Path directory, Spec spec) throws IOException {
        SplittableRandom random = new SplittableRandom(spec.seed());
        List<Entry> entries = new ArrayList<>();
        String ext = spec.markdown() ? ".md" : ".html";
        String root = "Export-" + hex(random);
        StringBuilder index = new StringBuilder("<html><body><ul>");
        int attachments = 0;
        List<String> topBases = new ArrayList<>();
        for (int p = 0; p < spec.pages(); p++) {
            String id = hex(random);
            String title = "문서 " + p;
            // 앞의 최상위 페이지 셋 아래로 나머지가 하위 페이지 폴더로 들어간다(노션 내보내기 계층 모양).
            String folder = topBases.size() < 3 ? root : topBases.get(p % 3);
            String base = folder + "/" + title + " " + id;
            if (topBases.size() < 3) {
                topBases.add(base);
            }
            String body = spec.markdown()
                    ? "# " + title + "\n\n본문 " + random.nextLong() + "\n"
                    : "<html><body><article><h1>" + title + "</h1><p>본문 " + random.nextLong()
                    + "</p><details><summary>토글</summary><p>숨김</p></details></article></body></html>";
            entries.add(new Entry(base + ext, body.getBytes(StandardCharsets.UTF_8), 0, 0));
            index.append("<li><a href=\"").append(base.substring(root.length() + 1)).append(ext).append("\">")
                    .append(title).append("</a></li>");
            for (int a = 0; a < spec.attachmentsPerPage(); a++) {
                entries.add(new Entry(base + "/첨부-" + a + ".bin", null, spec.seed() ^ (p * 31L + a),
                        spec.attachmentSize()));
                attachments++;
            }
        }
        for (int d = 0; d < spec.databases(); d++) {
            String id = hex(random);
            String base = root + "/데이터베이스 " + d + " " + id;
            if (spec.markdown()) {
                StringBuilder csv = new StringBuilder("Name,Status\n");
                for (int r = 0; r < spec.rowsPerDatabase(); r++) {
                    csv.append("행 ").append(r).append(",진행 중\n");
                }
                entries.add(new Entry(base + ".csv", csv.toString().getBytes(StandardCharsets.UTF_8), 0, 0));
            } else {
                StringBuilder table = new StringBuilder("<html><body><table class=\"collection-content\"><thead><tr>"
                        + "<th>Name</th><th>Status</th></tr></thead><tbody>");
                for (int r = 0; r < spec.rowsPerDatabase(); r++) {
                    String rowId = hex(random);
                    table.append("<tr><td><a href=\"데이터베이스 ").append(d).append(" ").append(id).append("/행 ")
                            .append(r).append(" ").append(rowId).append(".html\">행 ").append(r)
                            .append("</a></td><td>진행 중</td></tr>");
                    entries.add(new Entry(base + "/행 " + r + " " + rowId + ".html",
                            ("<html><body><article><h1>행 " + r + "</h1><table class=\"properties\"><tr><th>Status</th>"
                                    + "<td>진행 중</td></tr></table></article></body></html>")
                                    .getBytes(StandardCharsets.UTF_8), 0, 0));
                }
                table.append("</tbody></table></body></html>");
                entries.add(new Entry(base + ".html", table.toString().getBytes(StandardCharsets.UTF_8), 0, 0));
            }
        }
        if (!spec.markdown()) {
            index.append("</ul></body></html>");
            entries.add(0, new Entry(root + "/index.html", index.toString().getBytes(StandardCharsets.UTF_8), 0, 0));
        }
        Files.createDirectories(directory);
        List<Path> parts = new ArrayList<>();
        int perPart = Math.max(1, (entries.size() + spec.parts() - 1) / spec.parts());
        for (int part = 0; part < spec.parts(); part++) {
            Path file = directory.resolve(root + "-Part-" + (part + 1) + ".zip");
            try (OutputStream out = Files.newOutputStream(file); ZipOutputStream zip = new ZipOutputStream(out)) {
                for (int i = part * perPart; i < Math.min(entries.size(), (part + 1) * perPart); i++) {
                    Entry e = entries.get(i);
                    zip.putNextEntry(SyntheticConfluenceArchive.entry(e.name()));
                    if (e.text() != null) {
                        zip.write(e.text());
                    } else {
                        new SyntheticBytes(e.blobSeed(), e.blobSize()).writeTo(zip);
                    }
                    zip.closeEntry();
                }
            }
            parts.add(file);
        }
        return new Summary(parts, spec.pages() + spec.databases() * spec.rowsPerDatabase(), spec.databases(),
                attachments);
    }

    private static String hex(SplittableRandom random) {
        byte[] bytes = new byte[16];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) random.nextInt(256);
        }
        return HexFormat.of().formatHex(bytes);
    }
}
