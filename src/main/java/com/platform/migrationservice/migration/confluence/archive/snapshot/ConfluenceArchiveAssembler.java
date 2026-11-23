package com.platform.migrationservice.migration.confluence.archive.snapshot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.confluence.ConfluenceStorageNormalizer;
import com.platform.migrationservice.migration.confluence.ImportedPageWriter;
import com.platform.migrationservice.migration.confluence.archive.ArchiveCodes;
import com.platform.migrationservice.migration.confluence.archive.ArchiveException;
import com.platform.migrationservice.migration.confluence.archive.ArchiveIssue;
import com.platform.migrationservice.migration.confluence.archive.index.ArchiveObject;
import com.platform.migrationservice.migration.confluence.archive.index.ConfluenceArchiveIndex;

import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 색인에서 문서 하나를 조립해 **기존 DC 경로가 받는 모양**으로 내놓는다(어댑터).
 *
 * - 스냅샷 v1: {@code ConfluenceDcExtractHandler.trim}이 만드는 필드 그대로 — 기존 NORMALIZE·RESOLVE가 수정 없이 받는다.
 * - 댓글·지난 버전: DC REST 응답 항목과 같은 모양의 JSON — 기존 댓글/이력 변환 규칙(인라인 강등·답글 평탄화)을
 *   재사용하려면 추출기의 "원본 목록 → payload" 부분만 갈라 이 목록을 넘기면 된다(보고서 §연결).
 *
 * 원본 API 호출은 0이다. 엔티티 필드 이름은 버전마다 달라(Codex §3.3) 여러 이름을 차례로 본다.
 */
public final class ConfluenceArchiveAssembler {

    private static final int MAX_DEPTH = 1_000;
    private static final int MAX_TITLE = ImportedPageWriter.MAX_TITLE_LENGTH;

    private final ConfluenceArchiveIndex index;
    private final ObjectMapper mapper;
    private final ZoneId serverZone;

    public ConfluenceArchiveAssembler(ConfluenceArchiveIndex index, ObjectMapper mapper, ZoneId serverZone) {
        this.index = index;
        this.mapper = mapper;
        this.serverZone = serverZone;
    }

    // ── 발견 ──

    /**
     * 현재본 문서를 id 순서로 흘린다. spaceKey가 있으면 그 스페이스만(사이트 내보내기에서 한 스페이스 고르기).
     * 힙은 문서 수와 무관하다.
     */
    public void forEachPage(String spaceKey, Consumer<ArchivePageSummary> sink) {
        forEachPageAfter(spaceKey, null, sink);
    }

    /** afterId 다음 문서부터(id 순서) — 발견 재개용. */
    public void forEachPageAfter(String spaceKey, String afterId, Consumer<ArchivePageSummary> sink) {
        String wantedSpaceId = null;
        if (spaceKey != null && !spaceKey.isBlank()) {
            wantedSpaceId = index.spaceByKey(spaceKey)
                    .map(ArchiveObject::id)
                    .orElseThrow(() -> new ArchiveException(ArchiveCodes.SPACE_MISSING, spaceKey));
        }
        String filter = wantedSpaceId;
        index.forEachCurrentPageAfter(afterId, page -> {
            String spaceId = page.refId("space").orElse(null);
            if (filter != null && !filter.equals(spaceId)) {
                return;
            }
            String key = spaceId == null ? "" : index.space(spaceId).map(s -> s.textOr("", "key")).orElse("");
            sink.accept(new ArchivePageSummary(page.id(), type(page), page.textOr("", "title"),
                    (int) page.longValue("version", 1), ancestors(page, new ArrayList<>()), key, position(page)));
        });
    }

    // ── 조립 ──

    /**
     * @param historyVersions 지난 버전을 최근 몇 개까지 담을지(DC 경로의 `historyVersions`와 같은 의미, 0이면 담지 않음)
     * @param attachmentHistory 첨부 이전 버전도 담을지
     */
    public ArchivePageBundle assemble(String pageId, int historyVersions, boolean attachmentHistory) {
        ArchiveObject page = index.content(pageId)
                .filter(o -> "Page".equals(o.className()) || "BlogPost".equals(o.className()))
                .orElseThrow(() -> new ArchiveException(ArchiveCodes.PAGE_NOT_FOUND, "page:" + pageId));
        List<ArchiveIssue> issues = new ArrayList<>();
        String ref = "page:" + pageId;

        ObjectNode snapshot = mapper.createObjectNode();
        snapshot.put("snapshotVersion", ConfluenceStorageNormalizer.SNAPSHOT_VERSION);
        ObjectNode content = snapshot.putObject("content");
        content.put("id", page.id());
        content.put("type", type(page));
        content.put("status", "current");
        String title = page.textOr("", "title");
        if (title.length() > MAX_TITLE) {
            issues.add(ArchiveIssue.warning(ImportedPageWriter.TITLE_TRUNCATED, ref));
            title = title.substring(0, MAX_TITLE);
        }
        content.put("title", title);

        ObjectNode space = content.putObject("space");
        String spaceKey = "";
        Optional<ArchiveObject> spaceObject = page.refId("space").flatMap(index::space);
        if (spaceObject.isPresent()) {
            spaceKey = spaceObject.get().textOr("", "key");
            space.put("key", spaceKey);
            space.put("name", spaceObject.get().textOr("", "name"));
        } else {
            issues.add(ArchiveIssue.warning(ArchiveCodes.SPACE_MISSING, ref));
            space.put("key", "");
            space.put("name", "");
        }

        int currentVersion = (int) page.longValue("version", 1);
        ObjectNode version = content.putObject("version");
        version.put("number", currentVersion);
        version.put("when", date(page, "lastModificationDate", "lastModifiedDate", "creationDate"));

        ArrayNode ancestors = content.putArray("ancestors");
        for (String id : ancestors(page, issues)) {
            ancestors.addObject().put("id", id);
        }

        ObjectNode history = content.putObject("history");
        history.put("createdDate", date(page, "creationDate"));
        ObjectNode createdBy = history.putObject("createdBy");
        Person creator = person(page, issues, "creator", "creatorName");
        createdBy.put("username", creator.username);
        createdBy.put("displayName", creator.displayName);
        createdBy.put("email", creator.email);

        ArrayNode labels = content.putObject("metadata").putObject("labels").putArray("results");
        for (String label : labels(page.id())) {
            labels.addObject().put("name", label);
        }

        ObjectNode storage = content.putObject("body").putObject("storage");
        storage.put("value", storageBody(page.id(), ref, issues, true));
        storage.put("representation", "storage");

        List<ArchiveAttachmentRef> attachmentRefs = attachments(page.id(), attachmentHistory);
        ArrayNode attachmentResults = content.putObject("children").putObject("attachment").putArray("results");
        for (ArchiveAttachmentRef a : attachmentRefs) {
            if (!a.current()) {
                continue;
            }
            ObjectNode row = attachmentResults.addObject();
            row.put("id", a.attachmentId());
            row.put("title", a.fileName());
            row.put("mediaType", a.mediaType());
            row.put("fileSize", Math.max(0, a.fileSize()));
            row.put("version", a.version());
        }

        content.set("restrictions", restrictions(page.id(), issues));

        List<ObjectNode> comments = comments(page.id(), issues);
        List<ObjectNode> versions = history(page, currentVersion, historyVersions, issues);
        return new ArchivePageBundle(page.id(), spaceKey, snapshot, comments, versions, attachmentRefs, issues);
    }

    /** 원본 형제 순서(`position`). 없거나 숫자가 아니면 null — 발견 순서를 쓴다. */
    private static Integer position(ArchiveObject page) {
        long p = page.longValue("position", Long.MIN_VALUE);
        return p == Long.MIN_VALUE || p < 0 || p > Integer.MAX_VALUE ? null : (int) p;
    }

    private static String type(ArchiveObject page) {
        return "BlogPost".equals(page.className()) ? "blogpost" : "page";
    }

    private String date(ArchiveObject o, String... names) {
        return ArchiveDates.toIso(o.text(names), serverZone);
    }

    /** 루트 → 부모 순서의 조상 id. 순환·끊긴 사슬은 거기서 멈춘다(끊기면 그 아래가 새 루트가 된다). */
    private List<String> ancestors(ArchiveObject page, List<ArchiveIssue> issues) {
        Deque<String> chain = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        seen.add(page.id());
        Optional<String> parent = page.refId("parent");
        while (parent.isPresent()) {
            String id = parent.get();
            if (!seen.add(id) || chain.size() >= MAX_DEPTH) {
                issues.add(ArchiveIssue.warning(ArchiveCodes.PARENT_CYCLE, "page:" + page.id()));
                break;
            }
            Optional<ArchiveObject> next = index.content(id);
            if (next.isEmpty()) {
                break;
            }
            chain.addFirst(id);
            parent = next.get().refId("parent");
        }
        return new ArrayList<>(chain);
    }

    /** 현재 storage 본문. bodyType 2(XHTML storage) 또는 표기 없음을 받는다. 위키 마크업(0·1)만 있으면 거부. */
    private String storageBody(String contentId, String ref, List<ArchiveIssue> issues, boolean required) {
        List<ArchiveObject> bodies = new ArrayList<>(index.bodiesOf(contentId));
        if (bodies.isEmpty()) {
            if (required) {
                issues.add(ArchiveIssue.warning(ArchiveCodes.BODY_MISSING, ref));
            }
            return "";
        }
        bodies.sort(Comparator.comparingLong(o -> numeric(o.id())));
        ArchiveObject chosen = null;
        for (ArchiveObject b : bodies) {
            String bodyType = b.textOr("", "bodyType").trim();
            if (bodyType.isEmpty() || "2".equals(bodyType)) {
                chosen = b; // 마지막(가장 큰 id)이 남는다
            }
        }
        if (chosen == null) {
            throw new ArchiveException(ArchiveCodes.BODY_NOT_STORAGE, ref);
        }
        return chosen.textOr("", "body");
    }

    private record Person(String username, String displayName, String email) {
    }

    /**
     * 사용자 참조(ConfluenceUserImpl key) 또는 옛 이름 속성(creatorName 등)에서 사람을 찾는다.
     * 표시 이름은 crowd 사용자(사이트 내보내기)에만 있다 — 없으면 사용자 이름으로 대신한다.
     * Cloud는 name이 비고 accountId만 있을 수 있어 그것을 사용자 이름 자리에 둔다(주체 대조 어댑터가 해석).
     */
    private Person person(ArchiveObject o, List<ArchiveIssue> issues, String refName, String legacyName) {
        Optional<String> key = o.refId(refName);
        String username = null;
        String email = "";
        String displayName = null;
        if (key.isPresent()) {
            Optional<ArchiveObject> user = index.user(key.get());
            if (user.isPresent()) {
                username = user.get().text("name", "lowerName");
                email = user.get().textOr("", "email");
                if (username == null || username.isBlank()) {
                    username = user.get().text("atlassianAccountId", "accountId");
                }
            } else {
                issues.add(ArchiveIssue.warning(ArchiveCodes.USER_UNRESOLVED, "user:" + key.get()));
            }
        } else {
            username = o.text(legacyName);
        }
        if (username == null || username.isBlank()) {
            return new Person("", "", email);
        }
        Optional<ArchiveObject> crowd = index.crowdUser(username);
        if (crowd.isPresent()) {
            displayName = crowd.get().text("displayName");
            if (email.isBlank()) {
                email = crowd.get().textOr("", "emailAddress", "email");
            }
        }
        if (displayName == null || displayName.isBlank()) {
            displayName = username;
        }
        return new Person(username, displayName, email);
    }

    /** 전역·팀 라벨만(개인 `my`·즐겨찾기는 문서 속성이 아니다). 이름 순, 중복 제거. */
    private List<String> labels(String contentId) {
        Set<String> out = new java.util.TreeSet<>();
        for (ArchiveObject labelling : index.labellingsOf(contentId)) {
            labelling.refId("label").flatMap(index::label).ifPresent(label -> {
                String namespace = label.textOr("global", "namespace").trim().toLowerCase(Locale.ROOT);
                String name = label.textOr("", "name").trim();
                if (!name.isEmpty() && (namespace.isEmpty() || namespace.equals("global") || namespace.equals("team"))) {
                    out.add(name);
                }
            });
        }
        return new ArrayList<>(out);
    }

    /** 현재본 첨부(id 순) + 요청 시 이전 버전. 크기·MIME은 옛 속성 또는 ContentProperty(FILESIZE·MEDIA_TYPE)에서. */
    private List<ArchiveAttachmentRef> attachments(String pageId, boolean withHistory) {
        List<ArchiveObject> current = new ArrayList<>(index.attachmentsOf(pageId));
        current.sort(Comparator.comparingLong(o -> numeric(o.id())));
        List<ArchiveAttachmentRef> out = new ArrayList<>();
        for (ArchiveObject a : current) {
            out.add(attachmentRef(pageId, a, a.id(), true));
            if (withHistory) {
                List<ArchiveObject> versions = new ArrayList<>(index.versionsOf(a.id()));
                versions.removeIf(v -> !"Attachment".equals(v.className()));
                versions.sort(Comparator.comparingLong(ConfluenceArchiveAssembler::attachmentVersion));
                for (ArchiveObject v : versions) {
                    out.add(attachmentRef(pageId, v, a.id(), false));
                }
            }
        }
        return out;
    }

    private ArchiveAttachmentRef attachmentRef(String pageId, ArchiveObject a, String originalId, boolean current) {
        long size = a.longValue("fileSize", -1);
        String mediaType = a.text("contentType", "mediaType");
        if (size < 0 || mediaType == null) {
            for (ArchiveObject p : index.propertiesOf(a.id())) {
                String name = p.textOr("", "name");
                if (size < 0 && "FILESIZE".equals(name)) {
                    size = p.longValue("longValue", p.longValue("stringValue", -1));
                } else if (mediaType == null && "MEDIA_TYPE".equals(name)) {
                    mediaType = p.text("stringValue");
                }
            }
        }
        return new ArchiveAttachmentRef(pageId, a.id(), originalId, (int) attachmentVersion(a),
                a.textOr("", "title", "fileName"), mediaType == null ? "" : mediaType, size, current);
    }

    /** 첨부 버전 — 옛 형식은 `attachmentVersion`. */
    private static long attachmentVersion(ArchiveObject a) {
        long v = a.longValue("version", -1);
        return v >= 0 ? v : a.longValue("attachmentVersion", 1);
    }

    /** 제한(ContentPermissionSet View/Edit) → 스냅샷 restrictions(read/update의 users·groups). */
    private ObjectNode restrictions(String pageId, List<ArchiveIssue> issues) {
        ObjectNode out = mapper.createObjectNode();
        ObjectNode read = out.putObject("read");
        ObjectNode update = out.putObject("update");
        ArrayNode readUsers = read.putArray("users");
        ArrayNode readGroups = read.putArray("groups");
        ArrayNode updateUsers = update.putArray("users");
        ArrayNode updateGroups = update.putArray("groups");
        List<ArchiveObject> sets = new ArrayList<>(index.permissionSetsOf(pageId));
        sets.sort(Comparator.comparingLong(o -> numeric(o.id())));
        for (ArchiveObject set : sets) {
            String type = set.textOr("", "type").trim().toLowerCase(Locale.ROOT);
            boolean isRead = type.equals("view");
            boolean isUpdate = type.equals("edit");
            if (!isRead && !isUpdate) {
                continue;
            }
            List<ArchiveObject> permissions = new ArrayList<>(index.permissionsOf(set.id()));
            permissions.sort(Comparator.comparingLong(o -> numeric(o.id())));
            for (ArchiveObject permission : permissions) {
                String group = permission.text("groupName");
                if (group != null && !group.isBlank()) {
                    (isRead ? readGroups : updateGroups).add(group.trim());
                    continue;
                }
                Person person = person(permission, issues, "userSubject", "userName");
                ObjectNode row = (isRead ? readUsers : updateUsers).addObject();
                if (person.username.isBlank() && person.email.isBlank()) {
                    // 지워졌거나 못 찾는 사용자 — 버리면 그 사람만 걸린 제한이 "제한 없음"이 되어 문서가 열린다.
                    // 대조될 수 없는 표식을 남겨 제한 적용기가 fail-closed(요청자 단독)로 가게 한다(CLAUDE.md 장애 전파).
                    String key = permission.refId("userSubject").orElse(permission.textOr("?", "userName"));
                    row.put("username", "archive-unresolved:" + key);
                    row.put("displayName", "");
                    row.put("email", "");
                    continue;
                }
                row.put("username", person.username);
                row.put("displayName", person.displayName);
                row.put("email", person.email);
            }
        }
        return out;
    }

    /** 현재본 댓글(작성 순) — DC REST 댓글 항목 모양. */
    private List<ObjectNode> comments(String pageId, List<ArchiveIssue> issues) {
        List<ArchiveObject> source = new ArrayList<>(index.commentsOf(pageId));
        source.sort(Comparator.comparingLong(o -> numeric(o.id())));
        List<ObjectNode> out = new ArrayList<>();
        for (ArchiveObject comment : source) {
            String ref = "comment:" + comment.id();
            ObjectNode row = mapper.createObjectNode();
            row.put("id", comment.id());
            ArrayNode ancestors = row.putArray("ancestors");
            Deque<String> chain = new ArrayDeque<>();
            Set<String> seen = new HashSet<>(Set.of(comment.id()));
            Optional<String> parent = comment.refId("parent");
            while (parent.isPresent() && seen.add(parent.get()) && chain.size() < MAX_DEPTH) {
                chain.addFirst(parent.get());
                parent = index.content(parent.get()).flatMap(p -> p.refId("parent"));
            }
            chain.forEach(id -> ancestors.addObject().put("id", id));
            row.putObject("body").putObject("storage").put("value", storageBody(comment.id(), ref, issues, false));

            ObjectNode history = row.putObject("history");
            history.put("createdDate", date(comment, "creationDate"));
            Person author = person(comment, issues, "creator", "creatorName");
            ObjectNode createdBy = history.putObject("createdBy");
            createdBy.put("username", author.username);
            createdBy.put("displayName", author.displayName);
            createdBy.put("email", author.email);

            ObjectNode extensions = row.putObject("extensions");
            String selection = null;
            boolean inline = false;
            for (ArchiveObject p : index.propertiesOf(comment.id())) {
                String name = p.textOr("", "name");
                if (name.equals("inline-marker-ref") || name.equals("inline-comment")) {
                    inline = true;
                } else if (name.equals("inline-original-selection")) {
                    inline = true;
                    selection = p.text("stringValue");
                }
            }
            extensions.put("location", inline ? "inline" : "footer");
            if (inline) {
                extensions.putObject("inlineProperties").put("originalSelection", selection == null ? "" : selection);
            }
            out.add(row);
        }
        return out;
    }

    /** 지난 버전(최근 historyVersions개, 오래된 것부터) — DC REST 지난 버전 응답 모양. */
    private List<ObjectNode> history(ArchiveObject page, int currentVersion, int keep, List<ArchiveIssue> issues) {
        if (keep <= 0) {
            return List.of();
        }
        List<ArchiveObject> versions = new ArrayList<>(index.versionsOf(page.id()));
        versions.removeIf(v -> !page.className().equals(v.className()) || v.longValue("version", 0) >= currentVersion);
        versions.sort(Comparator.comparingLong(v -> v.longValue("version", 0)));
        if (versions.size() > keep) {
            issues.add(ArchiveIssue.info(ArchiveCodes.HISTORY_LIMITED, "page:" + page.id()));
            versions = versions.subList(versions.size() - keep, versions.size());
        }
        List<ObjectNode> out = new ArrayList<>();
        for (ArchiveObject v : versions) {
            ObjectNode row = mapper.createObjectNode();
            row.put("id", page.id());
            row.put("title", v.textOr("", "title"));
            ObjectNode version = row.putObject("version");
            version.put("number", (int) v.longValue("version", 0));
            version.put("when", date(v, "lastModificationDate", "lastModifiedDate", "creationDate"));
            version.put("message", v.textOr("", "versionComment"));
            Person editor = person(v, issues, "lastModifier", "lastModifierName");
            ObjectNode by = version.putObject("by");
            by.put("username", editor.username);
            by.put("displayName", editor.displayName);
            row.putObject("body").putObject("storage")
                    .put("value", storageBody(v.id(), "version:" + page.id() + "@" + v.longValue("version", 0), issues, false));
            out.add(row);
        }
        return out;
    }

    private static long numeric(String id) {
        try {
            return Long.parseLong(id);
        } catch (NumberFormatException | NullPointerException e) {
            return Long.MAX_VALUE;
        }
    }
}
