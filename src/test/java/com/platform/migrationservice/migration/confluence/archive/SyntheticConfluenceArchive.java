package com.platform.migrationservice.migration.confluence.archive;

import org.apache.commons.compress.archivers.zip.Zip64Mode;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;

import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Consumer;

/**
 * 테스트 전용 합성 컨플루언스 XML 내보내기 zip.
 *
 * entities.xml은 StAX writer로 zip 엔트리에 **직접 스트리밍**한다(메모리에 모으지 않음 — 10만 페이지도 힙 일정).
 * 첨부 바이트는 시드에서 결정적으로 만든다({@link #attachmentBytes}) — 테스트가 같은 바이트를 다시 만들어 대조한다.
 *
 * 객체 모양은 실물 DC 7/8 내보내기 구조를 따른다(Hibernate generic: `<object class package>`, `<id name="id">`,
 * 참조 속성 `<property name class package><id name="id">`, 사용자 `<id name="key">`). 실물처럼 자식 객체를
 * 부모보다 먼저 쓰는 경우를 섞어 "부모 먼저" 가정을 깨 본다.
 */
public final class SyntheticConfluenceArchive {

    /** 생성 옵션. */
    public static final class Options {
        public int pages = 10;
        public int historyVersions = 2;
        public boolean attachments = true;
        public boolean attachmentHistory = true;
        public int attachmentBytes = 64;
        public int commentEvery = 3;
        public int fanout = 5;
        public String spaceKey = "ENG";
        public boolean site = false;
        public boolean cloud = false;
        public boolean legacyAttachmentFields = false;
        /**
         * DC 8.0 이하·5.x 옛 형식: 버전 leaf 없는 첨부 경로, creatorName/lastModifierName, originalVersionId 스칼라,
         * fileName/attachmentVersion, 댓글 owner, 제한 userName. legacyAttachmentFields도 함께 켠다.
         */
        public boolean legacy = false;
        /** 0보다 크면 이 인덱스부터의 페이지는 두 번째 스페이스(키 {@link #secondSpaceKey})의 별도 트리다(사이트 내보내기). */
        public int secondSpaceFrom = 0;
        public String secondSpaceKey = "OPS";
        /** 0번 문서 보기 제한에 거는 사용자 key. 정의되지 않은 key면 "지워진 사용자"가 된다. */
        public String restrictionUserKey = null;
        public String prefix = "";
        public Zip64Mode zip64 = Zip64Mode.AsNeeded;
        /** 첨부 엔트리를 빼먹을 페이지 인덱스(-1이면 없음) — 엔트리 누락 검증용. */
        public int missingAttachmentAt = -1;
        /** 추가 엔트리(악성 이름 등)를 쓰는 훅. */
        public Consumer<ZipArchiveOutputStream> extraEntries = z -> { };
        /** entities.xml 앞에 끼울 원시 텍스트(XXE 등). null이면 정상 선언만. */
        public String rawPrologue = null;
    }

    public static final long SPACE_ID = 98_305L;
    public static final String[] USER_KEYS = {"8a7f808a1", "8a7f808a2", "8a7f808a3"};
    public static final String[] USER_NAMES = {"alice", "bob", "carol"};

    private SyntheticConfluenceArchive() {
    }

    /** 페이지 i의 현재본 id. */
    public static long pageId(int i) {
        return 1_000_000L + i * 100L;
    }

    public static long bodyId(long contentId) {
        return contentId + 50_000_000L;
    }

    public static long historyId(int i, int version) {
        return pageId(i) + version; // +1..+9
    }

    public static long attachmentId(int i) {
        return pageId(i) + 20;
    }

    public static long oldAttachmentId(int i) {
        return pageId(i) + 21;
    }

    public static long commentId(int i) {
        return pageId(i) + 30;
    }

    public static long replyId(int i) {
        return pageId(i) + 31;
    }

    public static int currentVersion(Options o) {
        return o.historyVersions + 1;
    }

    /** 결정적 첨부 바이트(페이지·버전별). */
    public static byte[] attachmentBytes(int page, int version, int size) {
        byte[] out = new byte[size];
        new Random(page * 31L + version).nextBytes(out);
        return out;
    }

    public static void write(Path zip, Options o) throws IOException {
        try (ZipArchiveOutputStream z = new ZipArchiveOutputStream(zip.toFile())) {
            z.setUseZip64(o.zip64);
            z.setEncoding("UTF-8");
            z.setUseLanguageEncodingFlag(true);

            put(z, o.prefix + "exportDescriptor.properties", descriptor(o).getBytes(StandardCharsets.UTF_8));

            ZipArchiveEntry entities = new ZipArchiveEntry(o.prefix + "entities.xml");
            z.putArchiveEntry(entities);
            writeEntities(new NonClosing(z), o);
            z.closeArchiveEntry();

            if (o.attachments) {
                for (int i = 0; i < o.pages; i++) {
                    if (i == o.missingAttachmentAt) {
                        continue;
                    }
                    if (o.legacy) {
                        String base = o.prefix + "attachments/" + pageId(i) + "/";
                        put(z, base + attachmentId(i), attachmentBytes(i, o.attachmentHistory ? 2 : 1, o.attachmentBytes));
                        if (o.attachmentHistory) {
                            put(z, base + oldAttachmentId(i), attachmentBytes(i, 1, o.attachmentBytes));
                        }
                        continue;
                    }
                    String dir = o.prefix + "attachments/" + pageId(i) + "/" + attachmentId(i) + "/";
                    if (o.attachmentHistory) {
                        put(z, dir + "1", attachmentBytes(i, 1, o.attachmentBytes));
                        put(z, dir + "2", attachmentBytes(i, 2, o.attachmentBytes));
                    } else {
                        put(z, dir + "1", attachmentBytes(i, 1, o.attachmentBytes));
                    }
                }
            }
            o.extraEntries.accept(z);
            z.finish();
        }
    }

    public static void put(ZipArchiveOutputStream z, String name, byte[] bytes) {
        try {
            ZipArchiveEntry e = new ZipArchiveEntry(name);
            z.putArchiveEntry(e);
            z.write(bytes);
            z.closeArchiveEntry();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static String descriptor(Options o) {
        StringBuilder sb = new StringBuilder("#Confluence export\n");
        sb.append("exportType=").append(o.site ? "all" : "space").append('\n');
        if (!o.site) {
            sb.append("spaceKey=").append(o.spaceKey).append('\n');
        }
        sb.append("backupAttachments=").append(o.attachments).append('\n');
        sb.append("createdByBuildNumber=").append(o.cloud ? "6452" : "9012").append('\n');
        sb.append("createdByVersionNumber=").append(o.cloud ? "1000.0.0-cloud" : "8.5.4").append('\n');
        sb.append("source=").append(o.cloud ? "cloud" : "server").append('\n');
        return sb.toString();
    }

    private static void writeEntities(OutputStream out, Options o) throws IOException {
        try {
            if (o.rawPrologue != null) {
                out.write(o.rawPrologue.getBytes(StandardCharsets.UTF_8));
            }
            XMLStreamWriter w = XMLOutputFactory.newFactory().createXMLStreamWriter(out, "UTF-8");
            if (o.rawPrologue == null) {
                w.writeStartDocument("UTF-8", "1.0");
            }
            w.writeStartElement("hibernate-generic");
            w.writeAttribute("datetime", "2026-11-01 09:00:00");

            // 자식(본문)을 부모보다 먼저 — 순서 가정 깨기
            for (int i = 0; i < Math.min(o.pages, 3); i++) {
                body(w, bodyId(pageId(i)), "Page", pageId(i), pageBody(i));
            }

            for (int u = 0; u < USER_KEYS.length; u++) {
                obj(w, "ConfluenceUserImpl", "com.atlassian.confluence.user", "key", USER_KEYS[u]);
                if (o.cloud) {
                    text(w, "name", null);
                    text(w, "atlassianAccountId", "5b10ac8d82e05b22cc7d4ef" + u);
                } else {
                    text(w, "name", USER_NAMES[u]);
                    text(w, "lowerName", USER_NAMES[u]);
                    text(w, "email", USER_NAMES[u] + "@example.com");
                }
                w.writeEndElement();
                if (o.site && !o.cloud) {
                    obj(w, "InternalUser", "com.atlassian.crowd.model.user", "id", Long.toString(900 + u));
                    text(w, "name", USER_NAMES[u]);
                    text(w, "lowerName", USER_NAMES[u]);
                    text(w, "displayName", USER_NAMES[u].toUpperCase() + " Kim");
                    text(w, "emailAddress", USER_NAMES[u] + "@corp.example.com");
                    w.writeEndElement();
                }
            }

            if (o.secondSpaceFrom > 0) {
                obj(w, "Space", "com.atlassian.confluence.spaces", "id", Long.toString(SPACE_ID + 1));
                text(w, "name", "Operations");
                text(w, "key", o.secondSpaceKey);
                w.writeEndElement();
            }
            obj(w, "Space", "com.atlassian.confluence.spaces", "id", Long.toString(SPACE_ID));
            text(w, "name", "Engineering");
            text(w, "key", o.spaceKey);
            text(w, "lowerKey", o.spaceKey.toLowerCase());
            ref(w, "homePage", "Page", "com.atlassian.confluence.pages", "id", Long.toString(pageId(0)));
            w.writeEndElement();

            // 모르는 클래스 — 분포만 센다
            obj(w, "BandanaRecord", "com.atlassian.confluence.setup.bandana", "id", "1");
            text(w, "context", "_GLOBAL");
            w.writeEndElement();

            obj(w, "Label", "com.atlassian.confluence.labels", "id", "7001");
            text(w, "name", "runbook");
            text(w, "namespace", "global");
            w.writeEndElement();
            obj(w, "Label", "com.atlassian.confluence.labels", "id", "7002");
            text(w, "name", "personal-fav");
            text(w, "namespace", "my");
            w.writeEndElement();

            int current = currentVersion(o);
            for (int i = 0; i < o.pages; i++) {
                long pid = pageId(i);
                String user = USER_KEYS[i % USER_KEYS.length];
                page(w, o, pid, i, current, null, parentOf(o, i), user);
                if (i >= 3) {
                    body(w, bodyId(pid), "Page", pid, pageBody(i));
                }
                for (int v = 1; v <= o.historyVersions; v++) {
                    long hid = historyId(i, v);
                    page(w, o, hid, i, v, pid, null, user);
                    body(w, bodyId(hid), "Page", hid, "<p>Page " + i + " v" + v + "</p>");
                }
                // 라벨: 짝수 페이지에 runbook(전역), 0번에 개인 라벨(제외 대상)
                if (i % 2 == 0) {
                    labelling(w, pid + 40, "7001", pid);
                }
                if (i == 0) {
                    labelling(w, pid + 41, "7002", pid);
                }
                if (o.attachments) {
                    int attVersion = o.attachmentHistory ? 2 : 1;
                    attachment(w, o, attachmentId(i), i, attVersion, null);
                    if (o.attachmentHistory) {
                        attachment(w, o, oldAttachmentId(i), i, 1, attachmentId(i));
                    }
                }
                if (o.commentEvery > 0 && i % o.commentEvery == 0) {
                    comment(w, o, commentId(i), pid, null, user, "<p>comment on " + i + "</p>");
                    comment(w, o, replyId(i), pid, commentId(i), USER_KEYS[(i + 1) % USER_KEYS.length],
                            "<p>reply on " + i + "</p>");
                    // 인라인 댓글 표시
                    property(w, pid + 32, replyId(i), "inline-original-selection", "selected text " + i, null);
                }
            }

            // 0번 페이지 제한: View = alice + group, Edit = bob
            if (o.pages > 0) {
                long pid = pageId(0);
                obj(w, "ContentPermissionSet", "com.atlassian.confluence.security", "id", "8001");
                text(w, "type", "View");
                ref(w, "owningContent", "Page", "com.atlassian.confluence.pages", "id", Long.toString(pid));
                w.writeEndElement();
                obj(w, "ContentPermission", "com.atlassian.confluence.security", "id", "8101");
                text(w, "type", "View");
                if (o.restrictionUserKey != null) {
                    ref(w, "userSubject", "ConfluenceUserImpl", "com.atlassian.confluence.user", "key", o.restrictionUserKey);
                } else {
                    userRef(w, o, "userSubject", "userName", 0);
                }
                ref(w, "owningSet", "ContentPermissionSet", "com.atlassian.confluence.security", "id", "8001");
                w.writeEndElement();
                obj(w, "ContentPermission", "com.atlassian.confluence.security", "id", "8102");
                text(w, "type", "View");
                text(w, "groupName", "confluence-admins");
                ref(w, "owningSet", "ContentPermissionSet", "com.atlassian.confluence.security", "id", "8001");
                w.writeEndElement();
                obj(w, "ContentPermissionSet", "com.atlassian.confluence.security", "id", "8002");
                text(w, "type", "Edit");
                ref(w, "owningContent", "Page", "com.atlassian.confluence.pages", "id", Long.toString(pid));
                w.writeEndElement();
                obj(w, "ContentPermission", "com.atlassian.confluence.security", "id", "8103");
                text(w, "type", "Edit");
                userRef(w, o, "userSubject", "userName", 1);
                ref(w, "owningSet", "ContentPermissionSet", "com.atlassian.confluence.security", "id", "8002");
                w.writeEndElement();
            }

            w.writeEndElement();
            w.writeEndDocument();
            w.flush();
        } catch (XMLStreamException e) {
            throw new IOException(e);
        }
    }

    /** 페이지 i의 부모 id(스페이스마다 따로 트리). 루트면 null. */
    public static Long parentOf(Options o, int i) {
        int base = o.secondSpaceFrom > 0 && i >= o.secondSpaceFrom ? o.secondSpaceFrom : 0;
        int j = i - base;
        return j == 0 ? null : pageId(base + (j - 1) / o.fanout);
    }

    public static String spaceKeyOf(Options o, int i) {
        return o.secondSpaceFrom > 0 && i >= o.secondSpaceFrom ? o.secondSpaceKey : o.spaceKey;
    }

    public static String pageBody(int i) {
        return "<h1>Page " + i + "</h1><p>본문 <strong>" + i + "</strong></p>";
    }

    public static String title(int i) {
        return "Page " + i;
    }

    private static int userIndex(String key) {
        for (int u = 0; u < USER_KEYS.length; u++) {
            if (USER_KEYS[u].equals(key)) {
                return u;
            }
        }
        throw new IllegalArgumentException(key);
    }

    /** 사용자 참조(새 형식) 또는 사용자 이름 스칼라(옛 형식). */
    private static void userRef(XMLStreamWriter w, Options o, String refName, String legacyName, int u)
            throws XMLStreamException {
        if (o.legacy) {
            text(w, legacyName, USER_NAMES[u]);
        } else {
            ref(w, refName, "ConfluenceUserImpl", "com.atlassian.confluence.user", "key", USER_KEYS[u]);
        }
    }

    private static void page(XMLStreamWriter w, Options o, long id, int i, int version, Long original, Long parent,
                             String user) throws XMLStreamException {
        obj(w, "Page", "com.atlassian.confluence.pages", "id", Long.toString(id));
        text(w, "title", title(i) + (original == null ? "" : " (v" + version + ")"));
        text(w, "lowerTitle", title(i).toLowerCase());
        text(w, "version", Integer.toString(version));
        userRef(w, o, "creator", "creatorName", userIndex(user));
        text(w, "creationDate", "2026-01-01 09:00:00.000");
        userRef(w, o, "lastModifier", "lastModifierName", userIndex(user));
        text(w, "lastModificationDate", "2026-01-0" + Math.min(9, version) + " 10:30:00.000");
        text(w, "versionComment", "edit " + version);
        if (original != null) {
            if (o.legacy) {
                text(w, "originalVersionId", Long.toString(original));
            } else {
                ref(w, "originalVersion", "Page", "com.atlassian.confluence.pages", "id", Long.toString(original));
            }
        }
        text(w, "contentStatus", "current");
        ref(w, "space", "Space", "com.atlassian.confluence.spaces", "id",
                Long.toString(o.secondSpaceFrom > 0 && i >= o.secondSpaceFrom ? SPACE_ID + 1 : SPACE_ID));
        if (parent != null) {
            ref(w, "parent", "Page", "com.atlassian.confluence.pages", "id", Long.toString(parent));
        }
        // 컬렉션은 담지 않지만 실물처럼 써 둔다(스캐너가 건너뛰는지 확인)
        w.writeStartElement("collection");
        w.writeAttribute("name", "bodyContents");
        w.writeAttribute("class", "java.util.Collection");
        w.writeStartElement("element");
        w.writeAttribute("class", "BodyContent");
        w.writeAttribute("package", "com.atlassian.confluence.core");
        w.writeStartElement("id");
        w.writeAttribute("name", "id");
        w.writeCharacters(Long.toString(bodyId(id)));
        w.writeEndElement();
        w.writeEndElement();
        w.writeEndElement();
        w.writeEndElement();
    }

    private static void body(XMLStreamWriter w, long id, String cls, long contentId, String xhtml)
            throws XMLStreamException {
        obj(w, "BodyContent", "com.atlassian.confluence.core", "id", Long.toString(id));
        w.writeStartElement("property");
        w.writeAttribute("name", "body");
        w.writeCData(xhtml);
        w.writeEndElement();
        ref(w, "content", cls, "com.atlassian.confluence.pages", "id", Long.toString(contentId));
        text(w, "bodyType", "2");
        w.writeEndElement();
    }

    private static void attachment(XMLStreamWriter w, Options o, long id, int i, int version, Long original)
            throws XMLStreamException {
        obj(w, "Attachment", "com.atlassian.confluence.pages", "id", Long.toString(id));
        text(w, o.legacy ? "fileName" : "title", "file-" + i + ".bin");
        text(w, o.legacy ? "attachmentVersion" : "version", Integer.toString(version));
        if (o.legacyAttachmentFields || o.legacy) {
            ref(w, "content", "Page", "com.atlassian.confluence.pages", "id", Long.toString(pageId(i)));
            text(w, "fileSize", Integer.toString(o.attachmentBytes));
            text(w, "contentType", "application/octet-stream");
        } else {
            ref(w, "containerContent", "Page", "com.atlassian.confluence.pages", "id", Long.toString(pageId(i)));
        }
        if (original != null) {
            ref(w, "originalVersion", "Attachment", "com.atlassian.confluence.pages", "id", Long.toString(original));
        }
        text(w, "contentStatus", "current");
        w.writeEndElement();
        if (!o.legacyAttachmentFields && !o.legacy) {
            property(w, id + 1_000_000_000L, id, "FILESIZE", null, (long) o.attachmentBytes);
            property(w, id + 2_000_000_000L, id, "MEDIA_TYPE", "application/octet-stream", null);
        }
    }

    private static void comment(XMLStreamWriter w, Options o, long id, long pageId, Long parent, String user,
                                String xhtml) throws XMLStreamException {
        obj(w, "Comment", "com.atlassian.confluence.pages", "id", Long.toString(id));
        ref(w, o.legacy ? "owner" : "containerContent", "Page", "com.atlassian.confluence.pages", "id",
                Long.toString(pageId));
        if (parent != null) {
            ref(w, "parent", "Comment", "com.atlassian.confluence.pages", "id", Long.toString(parent));
        }
        userRef(w, o, "creator", "creatorName", userIndex(user));
        text(w, "creationDate", "2026-02-01 12:00:00.000");
        text(w, "contentStatus", "current");
        text(w, "version", "1");
        w.writeEndElement();
        body(w, bodyId(id), "Comment", id, xhtml);
    }

    private static void labelling(XMLStreamWriter w, long id, String labelId, long contentId) throws XMLStreamException {
        obj(w, "Labelling", "com.atlassian.confluence.labels", "id", Long.toString(id));
        ref(w, "label", "Label", "com.atlassian.confluence.labels", "id", labelId);
        ref(w, "content", "Page", "com.atlassian.confluence.pages", "id", Long.toString(contentId));
        w.writeEndElement();
    }

    private static void property(XMLStreamWriter w, long id, long contentId, String name, String stringValue,
                                 Long longValue) throws XMLStreamException {
        obj(w, "ContentProperty", "com.atlassian.confluence.content", "id", Long.toString(id));
        text(w, "name", name);
        if (stringValue != null) {
            text(w, "stringValue", stringValue);
        }
        if (longValue != null) {
            text(w, "longValue", Long.toString(longValue));
        }
        ref(w, "content", "Attachment", "com.atlassian.confluence.pages", "id", Long.toString(contentId));
        w.writeEndElement();
    }

    private static void obj(XMLStreamWriter w, String cls, String pkg, String idName, String id)
            throws XMLStreamException {
        w.writeStartElement("object");
        w.writeAttribute("class", cls);
        w.writeAttribute("package", pkg);
        w.writeStartElement("id");
        w.writeAttribute("name", idName);
        w.writeCharacters(id);
        w.writeEndElement();
    }

    private static void text(XMLStreamWriter w, String name, String value) throws XMLStreamException {
        w.writeStartElement("property");
        w.writeAttribute("name", name);
        if (value != null) {
            w.writeCData(value);
        }
        w.writeEndElement();
    }

    private static void ref(XMLStreamWriter w, String name, String cls, String pkg, String idName, String id)
            throws XMLStreamException {
        w.writeStartElement("property");
        w.writeAttribute("name", name);
        w.writeAttribute("class", cls);
        w.writeAttribute("package", pkg);
        w.writeStartElement("id");
        w.writeAttribute("name", idName);
        w.writeCharacters(id);
        w.writeEndElement();
        w.writeEndElement();
    }

    /** zip 엔트리 스트림을 XMLStreamWriter가 닫지 못하게. */
    private static final class NonClosing extends OutputStream {
        private final OutputStream out;

        NonClosing(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }

        @Override
        public void close() {
            // 엔트리는 호출부가 닫는다
        }
    }

    /** 이름 목록 헬퍼(테스트 단언용). */
    public static List<String> attachmentEntryNames(Options o, int page) {
        List<String> names = new ArrayList<>();
        String dir = o.prefix + "attachments/" + pageId(page) + "/" + attachmentId(page) + "/";
        names.add(dir + "1");
        if (o.attachmentHistory) {
            names.add(dir + "2");
        }
        return names;
    }
}
