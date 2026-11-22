package com.platform.migrationservice.migration.confluence.archive.index;

import com.platform.migrationservice.migration.confluence.archive.ArchiveCodes;
import com.platform.migrationservice.migration.confluence.archive.ArchiveException;
import com.platform.migrationservice.migration.confluence.archive.ArchiveIssue;
import com.platform.migrationservice.migration.confluence.archive.ArchiveLayout;
import com.platform.migrationservice.migration.model.MigrationIssueSeverity;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * 완성된 색인 읽기. 여러 스레드(EXTRACT 워커들)가 함께 쓴다.
 *
 * 조회 결과는 해시 충돌을 거른 실제 객체다 — 키 후보를 읽어 id·참조를 대조한다.
 */
public final class ConfluenceArchiveIndex implements Closeable {

    private final Path workDir;
    private final ArchiveLayout layout;
    private final ExternalSortedIndex.Reader index;
    private final ArchiveSegmentStore.Reader segments;
    private final Properties manifest;

    private ConfluenceArchiveIndex(Path workDir, ArchiveLayout layout, ExternalSortedIndex.Reader index,
                                   ArchiveSegmentStore.Reader segments, Properties manifest) {
        this.workDir = workDir;
        this.layout = layout;
        this.index = index;
        this.segments = segments;
        this.manifest = manifest;
    }

    static ConfluenceArchiveIndex open(Path workDir, ArchiveLayout layout) throws IOException {
        Path manifestFile = workDir.resolve(ConfluenceArchiveIndexer.MANIFEST);
        if (!Files.exists(manifestFile)) {
            throw new ArchiveException(ArchiveCodes.INDEX_INCOMPLETE, workDir.getFileName().toString());
        }
        Properties manifest = ConfluenceArchiveIndexer.load(manifestFile);
        return new ConfluenceArchiveIndex(workDir, layout,
                new ExternalSortedIndex.Reader(workDir.resolve(ConfluenceArchiveIndexer.INDEX_FILE)),
                new ArchiveSegmentStore.Reader(workDir), manifest);
    }

    public ArchiveLayout layout() {
        return layout;
    }

    // ── 정방향 조회 ──

    /** content 테이블 객체(Page·BlogPost·Comment·Attachment). */
    public Optional<ArchiveObject> content(String id) {
        return first(IndexKind.CONTENT, id, o -> id.equals(o.id()));
    }

    public Optional<ArchiveObject> space(String id) {
        return first(IndexKind.SPACE, id, o -> id.equals(o.id()));
    }

    public Optional<ArchiveObject> spaceByKey(String key) {
        return first(IndexKind.SPACE_BY_KEY, key, o -> key.equalsIgnoreCase(o.textOr("", "key")));
    }

    public Optional<ArchiveObject> user(String key) {
        return first(IndexKind.USER, key, o -> key.equalsIgnoreCase(o.id()));
    }

    public Optional<ArchiveObject> crowdUser(String name) {
        return first(IndexKind.CROWD_USER, name,
                o -> name.equalsIgnoreCase(o.textOr("", "lowerName", "name")));
    }

    public Optional<ArchiveObject> label(String id) {
        return first(IndexKind.LABEL, id, o -> id.equals(o.id()));
    }

    // ── 역참조 조회 ──

    public List<ArchiveObject> bodiesOf(String contentId) {
        return refs(IndexKind.BODY_OF, contentId, "content");
    }

    public List<ArchiveObject> attachmentsOf(String contentId) {
        return refs(IndexKind.ATTACHMENT_OF, contentId, "containerContent", "content", "page");
    }

    public List<ArchiveObject> commentsOf(String contentId) {
        return refs(IndexKind.COMMENT_OF, contentId, "containerContent", "owner", "page", "content");
    }

    public List<ArchiveObject> labellingsOf(String contentId) {
        return refs(IndexKind.LABELLING_OF, contentId, "content", "labelable");
    }

    public List<ArchiveObject> permissionSetsOf(String contentId) {
        return refs(IndexKind.PERMISSION_SET_OF, contentId, "owningContent");
    }

    public List<ArchiveObject> permissionsOf(String setId) {
        return refs(IndexKind.PERMISSION_OF_SET, setId, "owningSet");
    }

    public List<ArchiveObject> propertiesOf(String contentId) {
        return refs(IndexKind.PROPERTY_OF, contentId, "content");
    }

    /** originalVersion이 이 객체인 지난 버전들(페이지 이력판·첨부 이전 버전). */
    public List<ArchiveObject> versionsOf(String contentId) {
        if (contentId == null || contentId.isBlank()) {
            return List.of();
        }
        List<ArchiveObject> out = new ArrayList<>();
        for (byte[] payload : index.lookup(IndexKind.VERSION_OF.key(contentId))) {
            ArchiveObject o = read(payload);
            if (o.refOrScalar("originalVersion", "originalVersionId").map(contentId::equals).orElse(false)) {
                out.add(o);
            }
        }
        return out;
    }

    /** 현재본 페이지·블로그를 id 순서로 흘린다. 힙은 블록 하나 분량이다. */
    public void forEachCurrentPage(Consumer<ArchiveObject> sink) {
        forEachCurrentPageAfter(null, sink);
    }

    /**
     * afterId 다음부터(키 순서) 흘린다 — 발견 재개 커서. null이면 처음부터.
     * 키 순서는 숫자 id 순서와 같다(컨플루언스 content id는 숫자다).
     */
    public void forEachCurrentPageAfter(String afterId, Consumer<ArchiveObject> sink) {
        long from = afterId == null || afterId.isBlank()
                ? IndexKind.CURRENT_PAGE.min()
                : IndexKind.CURRENT_PAGE.key(afterId) + 1;
        if (from > IndexKind.CURRENT_PAGE.max()) {
            return;
        }
        index.scan(from, IndexKind.CURRENT_PAGE.max(), (key, payload) -> sink.accept(read(payload)));
    }

    // ── 통계 ──

    public long storedObjects() {
        return Long.parseLong(manifest.getProperty("storedObjects", "0"));
    }

    public long segmentBytes() {
        return Long.parseLong(manifest.getProperty("segmentBytes", "0"));
    }

    public long indexMillis() {
        return Long.parseLong(manifest.getProperty("millis", "0"));
    }

    /** entities.xml의 클래스 분포(스키마 지문). 미지 클래스 진단에 쓴다. */
    public Map<String, Long> classCounts() {
        Map<String, Long> out = new TreeMap<>();
        for (String name : manifest.stringPropertyNames()) {
            if (name.startsWith("class.")) {
                out.put(name.substring(6), Long.parseLong(manifest.getProperty(name)));
            }
        }
        return out;
    }

    /** 색인 단계 이슈(상한까지). */
    public List<ArchiveIssue> scanIssues() {
        Path file = workDir.resolve(ConfluenceArchiveIndexer.ISSUES_FILE);
        if (!Files.exists(file)) {
            return List.of();
        }
        try {
            List<ArchiveIssue> out = new ArrayList<>();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String[] parts = line.split("\\|", 3);
                if (parts.length == 3) {
                    out.add(new ArchiveIssue(MigrationIssueSeverity.valueOf(parts[0]), parts[1], parts[2]));
                }
            }
            return out;
        } catch (IOException e) {
            throw ArchiveException.io("scan issues", e);
        }
    }

    // ── 내부 ──

    private Optional<ArchiveObject> first(IndexKind kind, String value, java.util.function.Predicate<ArchiveObject> match) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        for (byte[] payload : index.lookup(kind.key(value))) {
            ArchiveObject o = read(payload);
            if (match.test(o)) {
                return Optional.of(o);
            }
        }
        return Optional.empty();
    }

    private List<ArchiveObject> refs(IndexKind kind, String targetId, String... refNames) {
        if (targetId == null || targetId.isBlank()) {
            return List.of();
        }
        List<ArchiveObject> out = new ArrayList<>();
        for (byte[] payload : index.lookup(kind.key(targetId))) {
            ArchiveObject o = read(payload);
            if (o.refId(refNames).map(targetId::equals).orElse(false)) {
                out.add(o);
            }
        }
        return out;
    }

    private ArchiveObject read(byte[] payload) {
        ByteBuffer b = ByteBuffer.wrap(payload);
        return segments.read(b.getLong(), b.getInt());
    }

    @Override
    public void close() {
        try {
            index.close();
        } catch (IOException ignored) {
            // 읽기 전용
        }
        segments.close();
    }
}
