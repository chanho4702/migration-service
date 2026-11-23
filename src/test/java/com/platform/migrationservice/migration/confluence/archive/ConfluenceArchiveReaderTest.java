package com.platform.migrationservice.migration.confluence.archive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.confluence.ConfluenceNormalizationRequest;
import com.platform.migrationservice.migration.confluence.ConfluenceNormalizationResult;
import com.platform.migrationservice.migration.confluence.ConfluenceStorageNormalizer;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchiveAttachmentLocator;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchiveAttachmentRef;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchivePageBundle;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchivePageSummary;
import com.platform.migrationservice.migration.confluence.archive.source.ArchiveSource;
import com.platform.migrationservice.migration.confluence.archive.source.ArchiveSourceResolver;
import com.platform.migrationservice.migration.confluence.archive.source.DirectoryArchiveSource;
import com.platform.migrationservice.migration.ir.DocumentIrValidator;
import org.apache.commons.compress.archivers.zip.Zip64Mode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static com.platform.migrationservice.migration.confluence.archive.SyntheticConfluenceArchive.attachmentBytes;
import static com.platform.migrationservice.migration.confluence.archive.SyntheticConfluenceArchive.pageId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfluenceArchiveReaderTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ConfluenceStorageNormalizer NORMALIZER =
            new ConfluenceStorageNormalizer(JSON, new DocumentIrValidator(JSON));

    /** ConfluenceDcExtractHandler.trim이 만드는 content 필드 — 스냅샷 계약. */
    private static final Set<String> SNAPSHOT_CONTENT_FIELDS = Set.of("id", "type", "status", "title", "space",
            "version", "ancestors", "history", "metadata", "body", "children", "restrictions");

    @TempDir
    Path tmp;

    private ConfluenceArchiveReader openZip(SyntheticConfluenceArchive.Options o) throws Exception {
        Path mount = Files.createDirectories(tmp.resolve("mount"));
        SyntheticConfluenceArchive.write(mount.resolve("backup.zip"), o);
        ArchiveSourceResolver resolver = new ArchiveSourceResolver(mount, ArchiveLimits.defaults(), null);
        return ConfluenceArchiveReader.open(resolver, "backup.zip", tmp.resolve("work"),
                ArchiveLimits.defaults(), JSON, ZoneOffset.UTC);
    }

    @Test
    void 스페이스_내보내기에서_DC와_같은_스냅샷을_조립하고_기존_정규화기가_받는다() throws Exception {
        SyntheticConfluenceArchive.Options o = new SyntheticConfluenceArchive.Options();
        o.pages = 12;
        try (ConfluenceArchiveReader reader = openZip(o)) {
            assertThat(reader.descriptor().scope()).isEqualTo(ExportDescriptor.Scope.SPACE);
            assertThat(reader.descriptor().origin()).isEqualTo(ExportDescriptor.Origin.SERVER);
            assertThat(reader.descriptor().spaceKey()).isEqualTo("ENG");

            ArchivePageBundle bundle = reader.assemble(Long.toString(pageId(0)), 10, true);
            JsonNode content = bundle.snapshot().path("content");
            Set<String> fields = new TreeSet<>();
            content.fieldNames().forEachRemaining(fields::add);
            assertThat(fields).isEqualTo(new TreeSet<>(SNAPSHOT_CONTENT_FIELDS));
            assertThat(bundle.snapshot().path("snapshotVersion").asInt()).isEqualTo(1);
            assertThat(content.path("title").asText()).isEqualTo("Page 0");
            assertThat(content.path("type").asText()).isEqualTo("page");
            assertThat(content.at("/space/key").asText()).isEqualTo("ENG");
            assertThat(content.at("/space/name").asText()).isEqualTo("Engineering");
            assertThat(content.at("/version/number").asInt()).isEqualTo(3);
            assertThat(content.at("/version/when").asText()).isEqualTo("2026-01-03T10:30:00.000Z");
            assertThat(content.at("/history/createdDate").asText()).isEqualTo("2026-01-01T09:00:00.000Z");
            assertThat(content.at("/history/createdBy/username").asText()).isEqualTo("alice");
            assertThat(content.at("/history/createdBy/email").asText()).isEqualTo("alice@example.com");
            assertThat(content.at("/body/storage/value").asText()).isEqualTo(SyntheticConfluenceArchive.pageBody(0));
            // 전역 라벨만(개인 라벨 제외)
            assertThat(content.at("/metadata/labels/results").findValuesAsText("name")).containsExactly("runbook");
            // 첨부: 현재본만 스냅샷에, 버전은 2
            JsonNode attachments = content.at("/children/attachment/results");
            assertThat(attachments).hasSize(1);
            assertThat(attachments.get(0).path("title").asText()).isEqualTo("file-0.bin");
            assertThat(attachments.get(0).path("version").asInt()).isEqualTo(2);
            assertThat(attachments.get(0).path("fileSize").asLong()).isEqualTo(64);
            assertThat(attachments.get(0).path("mediaType").asText()).isEqualTo("application/octet-stream");
            // 제한
            assertThat(content.at("/restrictions/read/users/0/username").asText()).isEqualTo("alice");
            assertThat(content.at("/restrictions/read/groups/0").asText()).isEqualTo("confluence-admins");
            assertThat(content.at("/restrictions/update/users/0/username").asText()).isEqualTo("bob");
            // 지난 버전: 오래된 것부터
            assertThat(bundle.history()).hasSize(2);
            assertThat(bundle.history().get(0).at("/version/number").asInt()).isEqualTo(1);
            assertThat(bundle.history().get(1).at("/version/message").asText()).isEqualTo("edit 2");
            assertThat(bundle.history().get(1).at("/body/storage/value").asText()).isEqualTo("<p>Page 0 v2</p>");
            // 댓글: 최상위 + 답글(조상 = 부모 댓글), 답글은 인라인
            assertThat(bundle.comments()).hasSize(2);
            ObjectNode reply = bundle.comments().get(1);
            assertThat(reply.at("/ancestors/0/id").asText())
                    .isEqualTo(Long.toString(SyntheticConfluenceArchive.commentId(0)));
            assertThat(reply.at("/extensions/location").asText()).isEqualTo("inline");
            assertThat(reply.at("/extensions/inlineProperties/originalSelection").asText()).isEqualTo("selected text 0");
            assertThat(bundle.comments().get(0).at("/extensions/location").asText()).isEqualTo("footer");
            assertThat(bundle.comments().get(0).at("/history/createdBy/username").asText()).isEqualTo("alice");

            // 기존 NORMALIZE가 수정 없이 받는다
            ConfluenceNormalizationResult normalized = NORMALIZER.normalize(new ConfluenceNormalizationRequest(
                    bundle.snapshot(), "archive", Instant.now(), "a".repeat(64), "payload:1", Map.of()));
            assertThat(normalized.documentIr().path("title").asText()).isEqualTo("Page 0");
        }
    }

    @Test
    void 트리_조상과_발견_순회가_DC_발견_모델과_같다() throws Exception {
        SyntheticConfluenceArchive.Options o = new SyntheticConfluenceArchive.Options();
        o.pages = 31;
        o.fanout = 5;
        try (ConfluenceArchiveReader reader = openZip(o)) {
            List<ArchivePageSummary> pages = new ArrayList<>();
            reader.forEachPage(null, pages::add);
            assertThat(pages).hasSize(31); // 지난 버전은 발견에 나오지 않는다
            ArchivePageSummary p30 = pages.stream().filter(p -> p.id().equals(Long.toString(pageId(30))))
                    .findFirst().orElseThrow();
            // 30 → 부모 5 → 부모 0
            assertThat(p30.ancestors()).containsExactly(Long.toString(pageId(0)), Long.toString(pageId(5)));
            assertThat(p30.toContentSummary().parentId()).isEqualTo(Long.toString(pageId(5)));
            assertThat(p30.spaceKey()).isEqualTo("ENG");
            assertThat(p30.version()).isEqualTo(3);

            assertThatThrownBy(() -> reader.forEachPage("NOPE", p -> { }))
                    .isInstanceOf(ArchiveException.class)
                    .extracting("code").isEqualTo(ArchiveCodes.SPACE_MISSING);
        }
    }

    @Test
    void 첨부는_경로_규칙으로_엔트리를_찾아_바이트를_스트림으로_준다() throws Exception {
        SyntheticConfluenceArchive.Options o = new SyntheticConfluenceArchive.Options();
        o.pages = 4;
        o.missingAttachmentAt = 3;
        try (ConfluenceArchiveReader reader = openZip(o)) {
            ArchivePageBundle bundle = reader.assemble(Long.toString(pageId(1)), 0, true);
            assertThat(bundle.attachments()).hasSize(2);
            for (ArchiveAttachmentRef ref : bundle.attachments()) {
                ArchiveAttachmentLocator.Located located = reader.locate(ref);
                assertThat(located.sizeMismatch()).isFalse();
                try (InputStream in = reader.openAttachment(located)) {
                    assertThat(in.readAllBytes()).isEqualTo(attachmentBytes(1, ref.version(), 64));
                }
            }
            ArchiveAttachmentRef old = bundle.attachments().get(1);
            assertThat(old.current()).isFalse();
            assertThat(old.originalAttachmentId()).isEqualTo(Long.toString(SyntheticConfluenceArchive.attachmentId(1)));

            ArchivePageBundle missing = reader.assemble(Long.toString(pageId(3)), 0, false);
            assertThatThrownBy(() -> reader.locate(missing.attachments().get(0)))
                    .isInstanceOf(ArchiveException.class)
                    .extracting("code").isEqualTo(ArchiveCodes.ATTACHMENT_ENTRY_MISSING);
        }
    }

    @Test
    void 사이트_내보내기는_crowd_표시이름을_쓰고_폴더로_감싼_zip도_찾는다() throws Exception {
        SyntheticConfluenceArchive.Options o = new SyntheticConfluenceArchive.Options();
        o.pages = 3;
        o.site = true;
        o.prefix = "Confluence-site-export-20261101/";
        o.zip64 = Zip64Mode.Always;
        try (ConfluenceArchiveReader reader = openZip(o)) {
            assertThat(reader.descriptor().scope()).isEqualTo(ExportDescriptor.Scope.SITE);
            assertThat(reader.index().layout().prefix()).isEqualTo(o.prefix);
            ArchivePageBundle bundle = reader.assemble(Long.toString(pageId(1)), 0, false);
            assertThat(bundle.snapshot().at("/content/history/createdBy/displayName").asText()).isEqualTo("BOB Kim");
            List<ArchivePageSummary> eng = new ArrayList<>();
            reader.forEachPage("ENG", eng::add);
            assertThat(eng).hasSize(3);
            try (InputStream in = reader.openAttachment(reader.locate(bundle.attachments().get(0)))) {
                assertThat(in.readAllBytes()).isEqualTo(attachmentBytes(1, 2, 64));
            }
        }
    }

    @Test
    void Cloud_백업은_accountId를_사용자이름_자리에_두고_옛_첨부필드도_읽는다() throws Exception {
        SyntheticConfluenceArchive.Options o = new SyntheticConfluenceArchive.Options();
        o.pages = 2;
        o.cloud = true;
        o.legacyAttachmentFields = true;
        o.attachmentHistory = false;
        try (ConfluenceArchiveReader reader = openZip(o)) {
            assertThat(reader.descriptor().cloud()).isTrue();
            ArchivePageBundle bundle = reader.assemble(Long.toString(pageId(0)), 0, false);
            assertThat(bundle.snapshot().at("/content/history/createdBy/username").asText())
                    .isEqualTo("5b10ac8d82e05b22cc7d4ef0");
            JsonNode att = bundle.snapshot().at("/content/children/attachment/results/0");
            assertThat(att.path("fileSize").asLong()).isEqualTo(64);
            assertThat(att.path("mediaType").asText()).isEqualTo("application/octet-stream");
            try (InputStream in = reader.openAttachment(reader.locate(bundle.attachments().get(0)))) {
                assertThat(in.readAllBytes()).isEqualTo(attachmentBytes(0, 1, 64));
            }
        }
    }

    @Test
    void 옛_형식_이름과_버전_없는_첨부_경로를_받는다() throws Exception {
        SyntheticConfluenceArchive.Options o = new SyntheticConfluenceArchive.Options();
        o.pages = 4;
        o.legacy = true;
        o.site = true; // crowd 사용자 — creatorName으로 표시 이름을 찾는다
        try (ConfluenceArchiveReader reader = openZip(o)) {
            ArchivePageBundle bundle = reader.assemble(Long.toString(pageId(0)), 10, true);
            JsonNode content = bundle.snapshot().path("content");
            assertThat(content.at("/history/createdBy/username").asText()).isEqualTo("alice");
            assertThat(content.at("/history/createdBy/displayName").asText()).isEqualTo("ALICE Kim");
            assertThat(content.at("/restrictions/read/users/0/username").asText()).isEqualTo("alice");
            assertThat(content.at("/restrictions/update/users/0/username").asText()).isEqualTo("bob");
            assertThat(content.at("/children/attachment/results/0/title").asText()).isEqualTo("file-0.bin");
            assertThat(content.at("/children/attachment/results/0/version").asInt()).isEqualTo(2);
            assertThat(bundle.history()).hasSize(2); // originalVersionId 스칼라
            assertThat(bundle.comments()).hasSize(2); // owner
            for (ArchiveAttachmentRef ref : bundle.attachments()) {
                try (InputStream in = reader.openAttachment(reader.locate(ref))) {
                    assertThat(in.readAllBytes()).isEqualTo(attachmentBytes(0, ref.version(), 64));
                }
            }
        }
    }

    @Test
    void 지워진_사용자에게_걸린_제한은_버리지_않고_대조_불가_표식으로_남긴다() throws Exception {
        SyntheticConfluenceArchive.Options o = new SyntheticConfluenceArchive.Options();
        o.pages = 2;
        o.restrictionUserKey = "8a7f8deleted";
        try (ConfluenceArchiveReader reader = openZip(o)) {
            ArchivePageBundle bundle = reader.assemble(Long.toString(pageId(0)), 0, false);
            JsonNode users = bundle.snapshot().at("/content/restrictions/read/users");
            // 버리면 그 사용자만 걸린 제한이 "제한 없음"이 되어 문서가 열린다 — 표식이 남아 적용기가 fail-closed로 간다
            assertThat(users).hasSize(1);
            assertThat(users.get(0).path("username").asText()).isEqualTo("archive-unresolved:8a7f8deleted");
            assertThat(bundle.issues()).extracting(ArchiveIssue::code).contains(ArchiveCodes.USER_UNRESOLVED);
        }
    }

    @Test
    void 풀린_디렉터리_내보내기도_같은_결과다() throws Exception {
        SyntheticConfluenceArchive.Options o = new SyntheticConfluenceArchive.Options();
        o.pages = 5;
        Path zip = tmp.resolve("src.zip");
        SyntheticConfluenceArchive.write(zip, o);
        Path dir = Files.createDirectories(tmp.resolve("mount/unpacked"));
        try (ZipFile zf = new ZipFile(zip.toFile())) {
            Iterator<? extends ZipEntry> it = zf.entries().asIterator();
            while (it.hasNext()) {
                ZipEntry e = it.next();
                Path target = dir.resolve(e.getName());
                Files.createDirectories(target.getParent());
                try (InputStream in = zf.getInputStream(e)) {
                    Files.copy(in, target);
                }
            }
        }
        ArchiveSourceResolver resolver = new ArchiveSourceResolver(tmp.resolve("mount"), ArchiveLimits.defaults(), null);
        try (ConfluenceArchiveReader reader = ConfluenceArchiveReader.open(resolver, "unpacked", tmp.resolve("work"),
                ArchiveLimits.defaults(), JSON, ZoneOffset.UTC)) {
            ArchivePageBundle bundle = reader.assemble(Long.toString(pageId(2)), 10, true);
            assertThat(bundle.snapshot().at("/content/body/storage/value").asText())
                    .isEqualTo(SyntheticConfluenceArchive.pageBody(2));
            try (InputStream in = reader.openAttachment(reader.locate(bundle.attachments().get(0)))) {
                assertThat(in.readAllBytes()).isEqualTo(attachmentBytes(2, 2, 64));
            }
        }
    }

    @Test
    void 색인은_완료_표시가_있으면_재사용한다() throws Exception {
        SyntheticConfluenceArchive.Options o = new SyntheticConfluenceArchive.Options();
        o.pages = 3;
        Path mount = Files.createDirectories(tmp.resolve("mount"));
        SyntheticConfluenceArchive.write(mount.resolve("b.zip"), o);
        ArchiveSourceResolver resolver = new ArchiveSourceResolver(mount, ArchiveLimits.defaults(), null);
        Path work = tmp.resolve("work");
        try (ConfluenceArchiveReader reader = ConfluenceArchiveReader.open(resolver, "b.zip", work,
                ArchiveLimits.defaults(), JSON, ZoneOffset.UTC)) {
            assertThat(reader.index().classCounts()).containsEntry("BandanaRecord", 1L);
        }
        Path seg = work.resolve("entities/seg-00000.bin");
        long modified = Files.getLastModifiedTime(seg).toMillis();
        Thread.sleep(20);
        try (ConfluenceArchiveReader reader = ConfluenceArchiveReader.open(resolver, "b.zip", work,
                ArchiveLimits.defaults(), JSON, ZoneOffset.UTC)) {
            assertThat(reader.assemble(Long.toString(pageId(1)), 0, false).snapshot()
                    .at("/content/title").asText()).isEqualTo("Page 1");
        }
        assertThat(Files.getLastModifiedTime(seg).toMillis()).isEqualTo(modified);

        // 완료 표시가 없으면(중간에 죽음) 다시 만든다
        Files.delete(work.resolve("entities/index.properties"));
        try (ConfluenceArchiveReader reader = ConfluenceArchiveReader.open(resolver, "b.zip", work,
                ArchiveLimits.defaults(), JSON, ZoneOffset.UTC)) {
            assertThat(reader.index().storedObjects()).isPositive();
        }
    }

    @Test
    void 위키_마크업_본문만_있으면_조용히_비우지_않고_거부한다() throws Exception {
        SyntheticConfluenceArchive.Options o = new SyntheticConfluenceArchive.Options();
        o.pages = 1;
        o.attachments = false;
        Path mount = Files.createDirectories(tmp.resolve("mount"));
        Path zip = mount.resolve("w.zip");
        SyntheticConfluenceArchive.write(zip, o);
        // bodyType 2 → 1로 바꾼 아카이브를 디렉터리로 만든다
        Path dir = Files.createDirectories(mount.resolve("wiki"));
        try (ZipFile zf = new ZipFile(zip.toFile())) {
            for (ZipEntry e : java.util.Collections.list(zf.entries())) {
                byte[] bytes = zf.getInputStream(e).readAllBytes();
                if (e.getName().equals("entities.xml")) {
                    bytes = new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
                            .replace("<![CDATA[2]]>", "<![CDATA[1]]>").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                }
                Path target = dir.resolve(e.getName());
                Files.createDirectories(target.getParent());
                Files.write(target, bytes);
            }
        }
        ArchiveSource source = new DirectoryArchiveSource(dir, "wiki", ArchiveLimits.defaults());
        try (ConfluenceArchiveReader reader = ConfluenceArchiveReader.open(source, tmp.resolve("w"),
                ArchiveLimits.defaults(), JSON, ZoneOffset.UTC)) {
            assertThatThrownBy(() -> reader.assemble(Long.toString(pageId(0)), 0, false))
                    .isInstanceOf(ArchiveException.class)
                    .extracting("code").isEqualTo(ArchiveCodes.BODY_NOT_STORAGE);
        }
    }
}
