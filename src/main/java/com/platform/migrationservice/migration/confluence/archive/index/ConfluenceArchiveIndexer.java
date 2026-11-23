package com.platform.migrationservice.migration.confluence.archive.index;

import com.platform.migrationservice.migration.confluence.archive.ArchiveCodes;
import com.platform.migrationservice.migration.confluence.archive.ArchiveException;
import com.platform.migrationservice.migration.confluence.archive.ArchiveIssue;
import com.platform.migrationservice.migration.confluence.archive.ArchiveLayout;
import com.platform.migrationservice.migration.confluence.archive.ArchiveLimits;
import com.platform.migrationservice.migration.confluence.archive.source.ArchiveSource;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * 색인 단계: entities.xml을 한 번 훑어 필요한 객체를 세그먼트 파일에 적고, id·역참조 색인을 만든다.
 *
 * 산출물(작업 디렉터리):
 * - `seg-NNNNN.bin` — 객체 레코드(독립 압축)
 * - `objects.idx` — {@link IndexKind} 키 → (위치, 길이)
 * - `index.properties` — 완료 표시·지문·통계·클래스 분포(스키마 지문). 이 파일이 있어야 완료다
 * - `scan-issues.txt` — 스캔 이슈(상한까지)
 *
 * 재시작: 완료 표시와 지문(entities.xml 크기·CRC·위치)이 맞으면 다시 훑지 않는다. 중간에 죽었으면 완료 표시가
 * 없으므로 처음부터 다시 만든다 — 색인은 원본 읽기만 하는 결정적 단계라 다시 해도 결과가 같다.
 * (색인 위치를 PG `migration_archive_object`로 COPY하는 것은 원장 소유자(BE1)의 결정이다 — 지금은
 * 로컬 파일이 정본이고, 다중 노드는 작업 디렉터리를 공유 볼륨에 두거나 노드별로 색인을 다시 만든다.)
 *
 * 힙: 객체 하나 + 색인 런 버퍼(기본 256K행 × 20바이트 ≈ 5MB) + 클래스 분포 맵. entities.xml 크기와 무관하다.
 */
public final class ConfluenceArchiveIndexer {

    static final String MANIFEST = "index.properties";
    static final String INDEX_FILE = "objects.idx";
    static final String ISSUES_FILE = "scan-issues.txt";
    static final int PAYLOAD_WIDTH = 12;
    private static final int MAX_CLASS_NAMES = 1000;

    /** 담아 두는 클래스. 그 밖은 분포만 센다. */
    static final Set<String> CONTENT_CLASSES = Set.of("Page", "BlogPost", "Comment", "Attachment");
    private static final Set<String> STORED_CLASSES = Set.of("Page", "BlogPost", "Comment", "Attachment",
            "Space", "BodyContent", "ConfluenceUserImpl", "InternalUser", "Label", "Labelling",
            "ContentPermissionSet", "ContentPermission", "ContentProperty");
    /** ContentProperty 중 조립에 쓰는 것만 담는다(문서마다 수십 개씩 있어 다 담으면 색인이 커진다). */
    static final Set<String> USEFUL_CONTENT_PROPERTIES = Set.of("FILESIZE", "MEDIA_TYPE", "inline-marker-ref",
            "inline-original-selection", "inline-comment", "status");

    private final ArchiveLimits limits;
    private final int runCapacity;

    public ConfluenceArchiveIndexer(ArchiveLimits limits) {
        this(limits, 256 * 1024);
    }

    ConfluenceArchiveIndexer(ArchiveLimits limits, int runCapacity) {
        this.limits = limits;
        this.runCapacity = runCapacity;
    }

    /** 색인을 만들거나(필요하면) 기존 색인을 연다. */
    public ConfluenceArchiveIndex buildOrOpen(ArchiveSource source, Path workDir) {
        ArchiveLayout layout = ArchiveLayout.detect(source);
        String fingerprint = source.label() + "|" + layout.entities().name() + ":" + layout.entities().size() + ":"
                + layout.entities().crc() + ":" + layout.entities().handle();
        try {
            Files.createDirectories(workDir);
            Path manifest = workDir.resolve(MANIFEST);
            if (Files.exists(manifest) && fingerprint.equals(load(manifest).getProperty("fingerprint"))) {
                return ConfluenceArchiveIndex.open(workDir, layout);
            }
            clean(workDir);
            build(source, layout, workDir, fingerprint);
            return ConfluenceArchiveIndex.open(workDir, layout);
        } catch (IOException e) {
            throw ArchiveException.io("index " + workDir.getFileName(), e);
        }
    }

    private void build(ArchiveSource source, ArchiveLayout layout, Path workDir, String fingerprint)
            throws IOException {
        Map<String, Long> classCounts = new TreeMap<>();
        List<ArchiveIssue> issues = new ArrayList<>();
        long[] issueCount = {0};
        long[] stored = {0};
        long started = System.nanoTime();
        long rows;
        int segmentCount;
        long segmentBytes;

        try (ArchiveSegmentStore.Writer segments = new ArchiveSegmentStore.Writer(workDir);
             ExternalSortedIndex.Writer index = new ExternalSortedIndex.Writer(
                     workDir.resolve(INDEX_FILE), PAYLOAD_WIDTH, runCapacity);
             InputStream in = new BufferedInputStream(source.open(layout.entities()), 1 << 20)) {
            ByteBuffer payload = ByteBuffer.allocate(PAYLOAD_WIDTH);
            EntitiesXmlScanner scanner = new EntitiesXmlScanner(limits.maxXmlValueChars(), (cls, id, prop) -> {
                if (++issueCount[0] <= limits.maxIssues()) {
                    issues.add(ArchiveIssue.warning(ArchiveCodes.XML_VALUE_TOO_LARGE, cls + ":" + id + ":" + prop));
                }
            });
            scanner.scan(in, object -> {
                String cls = object.className() == null ? "?" : object.className();
                if (classCounts.containsKey(cls) || classCounts.size() < MAX_CLASS_NAMES) {
                    classCounts.merge(cls, 1L, Long::sum);
                }
                if (!STORED_CLASSES.contains(cls) || object.id() == null) {
                    return;
                }
                if ("ContentProperty".equals(cls)
                        && !USEFUL_CONTENT_PROPERTIES.contains(object.textOr("", "name"))) {
                    return;
                }
                List<Long> keys = keysFor(object);
                if (keys.isEmpty()) {
                    return;
                }
                long[] loc = segments.append(object);
                stored[0]++;
                for (long key : keys) {
                    payload.clear();
                    payload.putLong(loc[0]).putInt((int) loc[1]);
                    index.add(key, payload.array().clone());
                }
            });
            rows = index.finish();
            segmentCount = segments.segments();
            segmentBytes = segments.totalBytes();
        }
        // 여기부터는 writer가 전부 닫힌(버퍼를 다 내린) 뒤다 — 닫기 전에 완료 표시를 게시하면, 닫다가 죽었을 때
        // 잘린 마지막 세그먼트를 다음 실행이 "완료된 색인"으로 재사용한다(리뷰 63 P2).
        fsync(workDir);
        try (var writer = Files.newBufferedWriter(workDir.resolve(ISSUES_FILE), StandardCharsets.UTF_8)) {
            for (ArchiveIssue issue : issues) {
                writer.write(issue.severity() + "|" + issue.code() + "|" + issue.ref());
                writer.newLine();
            }
        }
        Properties props = new Properties();
        props.setProperty("fingerprint", fingerprint);
        props.setProperty("storedObjects", Long.toString(stored[0]));
        props.setProperty("indexRows", Long.toString(rows));
        props.setProperty("segments", Integer.toString(segmentCount));
        props.setProperty("segmentBytes", Long.toString(segmentBytes));
        props.setProperty("entitiesBytes", Long.toString(layout.entities().size()));
        props.setProperty("issues", Long.toString(issueCount[0]));
        props.setProperty("millis", Long.toString((System.nanoTime() - started) / 1_000_000));
        classCounts.forEach((cls, n) -> props.setProperty("class." + cls, Long.toString(n)));
        // 완료 표시는 마지막에, 임시 파일 → 이동으로(반쯤 쓴 manifest가 완료로 읽히지 않게)
        Path tmp = workDir.resolve(MANIFEST + ".tmp");
        try (var out = java.nio.channels.FileChannel.open(tmp, java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.TRUNCATE_EXISTING, java.nio.file.StandardOpenOption.WRITE)) {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            props.store(bytes, "confluence archive index");
            out.write(ByteBuffer.wrap(bytes.toByteArray()));
            out.force(true);
        }
        Files.move(tmp, workDir.resolve(MANIFEST), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    /** 세그먼트·색인 파일을 디스크까지 내린다(완료 표시를 게시하기 전에). */
    private static void fsync(Path workDir) throws IOException {
        try (Stream<Path> files = Files.list(workDir)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                String name = p.getFileName().toString();
                if (Files.isRegularFile(p) && (name.startsWith("seg-") || name.equals(INDEX_FILE))) {
                    try (var ch = java.nio.channels.FileChannel.open(p, java.nio.file.StandardOpenOption.WRITE)) {
                        ch.force(true);
                    }
                }
            }
        }
    }

    /** 객체 하나가 만드는 색인 키들. 비어 있으면 담지 않는다. */
    static List<Long> keysFor(ArchiveObject o) {
        List<Long> keys = new ArrayList<>(3);
        String cls = o.className();
        switch (cls) {
            case "Page", "BlogPost", "Comment", "Attachment" -> {
                keys.add(IndexKind.CONTENT.key(o.id()));
                // 지난 버전 판정은 contentStatus가 아니라 originalVersion으로 한다(현재본·이력판 모두 current일 수 있다).
                // 옛 형식은 스칼라 originalVersionId를 쓴다.
                var original = o.refOrScalar("originalVersion", "originalVersionId");
                if (original.isPresent()) {
                    keys.add(IndexKind.VERSION_OF.key(original.get()));
                    break;
                }
                String status = o.textOr("current", "contentStatus").trim();
                if (!status.isEmpty() && !"current".equalsIgnoreCase(status)) {
                    break; // 초안·휴지통은 옮기지 않는다(현재본만 발견)
                }
                switch (cls) {
                    case "Page", "BlogPost" -> keys.add(IndexKind.CURRENT_PAGE.key(o.id()));
                    case "Attachment" -> o.refId("containerContent", "content", "page")
                            .ifPresent(c -> keys.add(IndexKind.ATTACHMENT_OF.key(c)));
                    case "Comment" -> o.refId("containerContent", "owner", "page", "content")
                            .ifPresent(c -> keys.add(IndexKind.COMMENT_OF.key(c)));
                    default -> {
                    }
                }
            }
            case "BodyContent" -> o.refId("content").ifPresent(c -> keys.add(IndexKind.BODY_OF.key(c)));
            case "Space" -> {
                keys.add(IndexKind.SPACE.key(o.id()));
                String key = o.text("key");
                if (key != null && !key.isBlank()) {
                    keys.add(IndexKind.SPACE_BY_KEY.key(key));
                }
            }
            case "ConfluenceUserImpl" -> keys.add(IndexKind.USER.key(o.id()));
            case "InternalUser" -> {
                String name = o.text("lowerName", "name");
                if (name != null && !name.isBlank()) {
                    keys.add(IndexKind.CROWD_USER.key(name));
                }
            }
            case "Label" -> keys.add(IndexKind.LABEL.key(o.id()));
            case "Labelling" -> o.refId("content", "labelable")
                    .ifPresent(c -> keys.add(IndexKind.LABELLING_OF.key(c)));
            case "ContentPermissionSet" -> o.refId("owningContent")
                    .ifPresent(c -> keys.add(IndexKind.PERMISSION_SET_OF.key(c)));
            case "ContentPermission" -> o.refId("owningSet")
                    .ifPresent(s -> keys.add(IndexKind.PERMISSION_OF_SET.key(s)));
            case "ContentProperty" -> o.refId("content")
                    .ifPresent(c -> keys.add(IndexKind.PROPERTY_OF.key(c)));
            default -> {
            }
        }
        return keys;
    }

    static Properties load(Path manifest) throws IOException {
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(manifest)) {
            props.load(in);
        }
        return props;
    }

    /** 반쯤 만든 색인 산출물을 지운다. 작업 디렉터리의 다른 파일(zip 색인)은 건드리지 않는다. */
    private static void clean(Path workDir) throws IOException {
        try (Stream<Path> files = Files.list(workDir)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                String name = p.getFileName().toString();
                if (name.startsWith("seg-") || name.startsWith(INDEX_FILE) || name.equals(ISSUES_FILE)
                        || name.startsWith(MANIFEST)) {
                    if (Files.isDirectory(p)) {
                        try (Stream<Path> inner = Files.list(p)) {
                            for (Path q : (Iterable<Path>) inner::iterator) {
                                Files.deleteIfExists(q);
                            }
                        }
                    }
                    Files.deleteIfExists(p);
                }
            }
        }
    }
}
