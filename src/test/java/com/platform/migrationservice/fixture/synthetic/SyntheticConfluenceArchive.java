package com.platform.migrationservice.fixture.synthetic;

import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 생성형 컨플루언스 XML 백업 zip(W0, AC-0.1). entities.xml을 StAX writer로 **zip 엔트리에 직접** 흘려 쓴다 —
 * 디스크에 풀어 두지 않고, 힙도 페이지 수와 무관하다. 같은 시드면 바이트 단위로 같은 zip이 나온다
 * (엔트리 시각·순서 고정).
 *
 * <p>구조는 DC/Server 사이트 백업의 일반 형상(Hibernate 객체 그래프)을 흉내 낸다: Space·Page(부모·위치·버전·
 * 이력판)·BodyContent·Attachment(+ attachments/{pageId}/{attachmentId}/{version} 엔트리)·Comment. 실제
 * 버전별 차이(R-01)는 W4가 실측 픽스처로 따로 고정한다 — 이 생성기는 규모·스트리밍 경로 검증용이다.
 */
public final class SyntheticConfluenceArchive {

    public static final FileTime FIXED_TIME = FileTime.fromMillis(1_767_225_600_000L); // 2026-01-01T00:00:00Z

    /** 첨부 크기 분포 한 구간: 이 비율로 [min, max] 사이 크기. */
    public record SizeBand(double share, long min, long max) {
    }

    /** §A-2 분포를 축소한 기본값(대부분 작은 파일, 가끔 수 MB). */
    public static final List<SizeBand> DEFAULT_SIZES = List.of(
            new SizeBand(0.93, 1_024, 256 * 1024),
            new SizeBand(0.069, 256 * 1024, 4 * 1024 * 1024),
            new SizeBand(0.001, 4 * 1024 * 1024, 16 * 1024 * 1024));

    public record Spec(long seed, int spaces, int pages, int historyVersions, int attachmentsPerPage,
                       List<SizeBand> sizes, int commentsPerPage, boolean cloud) {

        public static Spec small(long seed) {
            return new Spec(seed, 1, 20, 2, 1, DEFAULT_SIZES, 1, false);
        }
    }

    /** 생성 결과 요약(테스트가 대조에 쓴다). */
    public record Summary(int pages, int bodyVersions, int attachments, long attachmentBytes, int comments) {
    }

    private SyntheticConfluenceArchive() {
    }

    public static Summary write(Path zipFile, Spec spec) throws IOException {
        try (OutputStream file = Files.newOutputStream(zipFile);
             ZipOutputStream zip = new ZipOutputStream(file)) {
            putText(zip, "exportDescriptor.properties", descriptor(spec));
            ZipEntry entities = entry("entities.xml");
            zip.putNextEntry(entities);
            List<long[]> attachments = new ArrayList<>(); // {pageId, attachmentId, version, size, seed}
            Summary summary;
            try {
                summary = writeEntities(new NonClosing(zip), spec, attachments);
            } catch (XMLStreamException e) {
                throw new IOException(e);
            }
            zip.closeEntry();
            for (long[] a : attachments) {
                ZipEntry entry = entry("attachments/" + a[0] + "/" + a[1] + "/" + a[2]);
                zip.putNextEntry(entry);
                new SyntheticBytes(a[4], a[3]).writeTo(zip);
                zip.closeEntry();
            }
            return summary;
        }
    }

    private static Summary writeEntities(OutputStream out, Spec spec, List<long[]> attachments)
            throws XMLStreamException {
        XMLStreamWriter xml = XMLOutputFactory.newFactory().createXMLStreamWriter(out, "UTF-8");
        SplittableRandom random = new SplittableRandom(spec.seed());
        xml.writeStartDocument("UTF-8", "1.0");
        xml.writeStartElement("hibernate-generic");
        xml.writeAttribute("datetime", "2026-01-01 00:00:00");
        long nextId = 1_000;
        long[] spaceIds = new long[spec.spaces()];
        for (int s = 0; s < spec.spaces(); s++) {
            spaceIds[s] = ++nextId;
            object(xml, "Space", "com.atlassian.confluence.spaces", spaceIds[s]);
            property(xml, "key", "SP" + s);
            property(xml, "name", "합성 스페이스 " + s);
            xml.writeEndElement();
        }
        int bodies = 0;
        int attachmentCount = 0;
        long attachmentBytes = 0;
        int comments = 0;
        long pageBase = nextId + 1;
        for (int p = 0; p < spec.pages(); p++) {
            long pageId = pageBase + p * 100L;
            long spaceId = spaceIds[p % spec.spaces()];
            Long parent = p < spec.spaces() ? null : pageBase + ((p - spec.spaces()) / 5) * 100L;
            // 현재본 + 이력판(originalVersion이 현재본을 가리킨다)
            for (int v = spec.historyVersions(); v >= 0; v--) {
                boolean current = v == 0;
                long contentId = current ? pageId : pageId + 50 + v;
                long bodyId = pageId + 10 + v;
                object(xml, "Page", "com.atlassian.confluence.pages", contentId);
                property(xml, "title", "합성 문서 " + p);
                ref(xml, "space", "Space", spaceId);
                if (parent != null && current) {
                    ref(xml, "parent", "Page", parent);
                }
                property(xml, "position", String.valueOf(p % 5));
                property(xml, "version", String.valueOf(spec.historyVersions() + 1 - v));
                property(xml, "contentStatus", current ? "current" : "historical");
                if (!current) {
                    ref(xml, "originalVersion", "Page", pageId);
                }
                property(xml, "lastModificationDate", "2026-01-0" + (1 + (v % 9)) + " 00:00:00.000");
                xml.writeEndElement();
                object(xml, "BodyContent", "com.atlassian.confluence.core", bodyId);
                cdata(xml, "body", "<p>합성 본문 " + p + " v" + v + " " + random.nextLong() + "</p>");
                ref(xml, "content", "Page", contentId);
                property(xml, "bodyType", "2");
                xml.writeEndElement();
                bodies++;
            }
            for (int a = 0; a < spec.attachmentsPerPage(); a++) {
                long attachmentId = pageId + 80 + a;
                long size = size(random, spec.sizes());
                object(xml, "Attachment", "com.atlassian.confluence.pages", attachmentId);
                property(xml, "title", "file-" + p + "-" + a + ".bin");
                ref(xml, "containerContent", "Page", pageId);
                property(xml, "version", "1");
                property(xml, "contentStatus", "current");
                property(xml, "fileSize", String.valueOf(size));
                property(xml, "mediaType", "application/octet-stream");
                xml.writeEndElement();
                attachments.add(new long[]{pageId, attachmentId, 1, size, spec.seed() ^ attachmentId});
                attachmentCount++;
                attachmentBytes += size;
            }
            for (int c = 0; c < spec.commentsPerPage(); c++) {
                long commentId = pageId + 90 + c;
                object(xml, "Comment", "com.atlassian.confluence.pages", commentId);
                ref(xml, "containerContent", "Page", pageId);
                property(xml, "contentStatus", "current");
                xml.writeEndElement();
                object(xml, "BodyContent", "com.atlassian.confluence.core", commentId + 1_000_000_000L);
                cdata(xml, "body", "<p>댓글 " + c + "</p>");
                ref(xml, "content", "Comment", commentId);
                property(xml, "bodyType", "2");
                xml.writeEndElement();
                comments++;
            }
        }
        xml.writeEndElement();
        xml.writeEndDocument();
        xml.flush();
        return new Summary(spec.pages(), bodies, attachmentCount, attachmentBytes, comments);
    }

    private static long size(SplittableRandom random, List<SizeBand> bands) {
        double roll = random.nextDouble();
        double acc = 0;
        for (SizeBand band : bands) {
            acc += band.share();
            if (roll <= acc) {
                return band.min() + (band.max() <= band.min() ? 0 : random.nextLong(band.max() - band.min()));
            }
        }
        SizeBand last = bands.get(bands.size() - 1);
        return last.min();
    }

    private static String descriptor(Spec spec) {
        return "#Synthetic Confluence export\n"
                + "exportType=all\n"
                + "buildNumber=" + (spec.cloud() ? "6452" : "9012") + "\n"
                + "createdByBuildNumber=" + (spec.cloud() ? "6452" : "9012") + "\n"
                + (spec.cloud() ? "source=cloud\n" : "source=server\n")
                + "backupAttachments=true\n";
    }

    private static void object(XMLStreamWriter xml, String clazz, String pkg, long id) throws XMLStreamException {
        xml.writeStartElement("object");
        xml.writeAttribute("class", clazz);
        xml.writeAttribute("package", pkg);
        xml.writeStartElement("id");
        xml.writeAttribute("name", "id");
        xml.writeCharacters(String.valueOf(id));
        xml.writeEndElement();
    }

    private static void property(XMLStreamWriter xml, String name, String value) throws XMLStreamException {
        xml.writeStartElement("property");
        xml.writeAttribute("name", name);
        xml.writeCharacters(value);
        xml.writeEndElement();
    }

    private static void cdata(XMLStreamWriter xml, String name, String value) throws XMLStreamException {
        xml.writeStartElement("property");
        xml.writeAttribute("name", name);
        xml.writeCData(value);
        xml.writeEndElement();
    }

    private static void ref(XMLStreamWriter xml, String name, String clazz, long id) throws XMLStreamException {
        xml.writeStartElement("property");
        xml.writeAttribute("name", name);
        xml.writeAttribute("class", clazz);
        xml.writeStartElement("id");
        xml.writeAttribute("name", "id");
        xml.writeCharacters(String.valueOf(id));
        xml.writeEndElement();
        xml.writeEndElement();
    }

    static ZipEntry entry(String name) {
        ZipEntry entry = new ZipEntry(name);
        entry.setLastModifiedTime(FIXED_TIME);
        entry.setTime(FIXED_TIME.toMillis());
        return entry;
    }

    static void putText(ZipOutputStream zip, String name, String text) throws IOException {
        zip.putNextEntry(entry(name));
        zip.write(text.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    /** StAX writer가 close로 zip 스트림까지 닫지 않게. */
    static final class NonClosing extends FilterOutputStream {
        NonClosing(OutputStream out) {
            super(out);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
        }

        @Override
        public void close() throws IOException {
            flush();
        }
    }
}
