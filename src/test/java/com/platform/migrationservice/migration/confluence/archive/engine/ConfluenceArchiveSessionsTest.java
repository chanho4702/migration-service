package com.platform.migrationservice.migration.confluence.archive.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.blob.BlobSource;
import com.platform.migrationservice.migration.blob.BlobSourceOpener;
import com.platform.migrationservice.migration.confluence.archive.SyntheticConfluenceArchive;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchiveAttachmentRef;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.source.MigrationSourcePaths;
import com.platform.migrationservice.migration.staging.StagingVolume;
import com.platform.migrationservice.migration.confluence.archive.source.S3RangeReaderFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static com.platform.migrationservice.migration.confluence.archive.SyntheticConfluenceArchive.attachmentBytes;
import static com.platform.migrationservice.migration.confluence.archive.SyntheticConfluenceArchive.pageId;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 리뷰 72 #8·#5 — 빌린 세션은 상한·무효화로 닫히지 않고(전송 중 채널 보호), 무효화 뒤에는 같은 경로의 새 원본을 지문으로
 * 알아보고 새 색인으로 연다.
 */
class ConfluenceArchiveSessionsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tmp;

    private Path mount;
    private ConfluenceArchiveSessions sessions;

    @BeforeEach
    void setUp() throws Exception {
        mount = Files.createDirectories(tmp.resolve("mount"));
        sessions = new ConfluenceArchiveSessions(new MigrationSourcePaths(mount.toString()),
                new StagingVolume(tmp.resolve("staging").toString(), Long.MAX_VALUE, 0.99),
                new S3RangeReaderFactory("", "us-east-1", "", "", true), JSON, "UTC", 1, Duration.ofMinutes(30));
    }

    @AfterEach
    void tearDown() {
        sessions.closeAll();
    }

    private MigrationSource source(long jobId, String relative) {
        ObjectNode config = JSON.createObjectNode();
        config.putObject("location").put("kind", "MOUNT").put("path", relative);
        return MigrationSource.ofConfig(jobId, config.toString(), null);
    }

    private static SyntheticConfluenceArchive.Options options(int attachmentBytes) {
        SyntheticConfluenceArchive.Options o = new SyntheticConfluenceArchive.Options();
        o.pages = 3;
        o.attachmentBytes = attachmentBytes;
        return o;
    }

    private BlobSource blob(long jobId, MigrationSource source, int page) {
        ArchiveAttachmentRef ref = new ArchiveAttachmentRef(Long.toString(pageId(page)),
                Long.toString(SyntheticConfluenceArchive.attachmentId(page)),
                Long.toString(SyntheticConfluenceArchive.attachmentId(page)), 2, "file-" + page + ".bin", "", -1, true);
        String locator = ConfluenceArchiveBlobLedger.toBlob(Long.toString(pageId(page)), ref).locatorJson();
        ConfluenceArchiveBlobSourceOpener opener = new ConfluenceArchiveBlobSourceOpener(sessions,
                (MigrationSourceRepository) null);
        try {
            return opener.open(new BlobSourceOpener.Context(jobId, MigrationProvider.CONFLUENCE_ARCHIVE, null,
                    JSON.readTree(locator), source));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void 전송_중인_첨부_스트림은_상한을_넘는_다른_잡이_열어도_닫히지_않는다() throws Exception {
        SyntheticConfluenceArchive.write(mount.resolve("a.zip"), options(200_000));
        SyntheticConfluenceArchive.write(mount.resolve("b.zip"), options(64));
        MigrationSource a = source(1, "a.zip");
        MigrationSource b = source(2, "b.zip");

        try (InputStream stream = blob(1, a, 1).open(0)) {
            byte[] first = stream.readNBytes(1000);
            // 상한 1 — 잡 2가 세션을 연다. 잡 1은 빌린 채(스트림)라 닫히면 안 된다
            try (ConfluenceArchiveSessions.Lease other = sessions.lease(2, b)) {
                assertThat(other.reader().descriptor().spaceKey()).isEqualTo("ENG");
            }
            assertThat(sessions.refsSnapshot()).containsKey(1L);
            byte[] rest = stream.readAllBytes();
            byte[] all = new byte[first.length + rest.length];
            System.arraycopy(first, 0, all, 0, first.length);
            System.arraycopy(rest, 0, all, first.length, rest.length);
            assertThat(all).isEqualTo(attachmentBytes(1, 2, 200_000));
        }
        // 반납 뒤 다음 열기에서 상한까지 정리된다(빌린 사람 0인 것만)
        try (ConfluenceArchiveSessions.Lease again = sessions.lease(2, b)) {
            assertThat(again.reader()).isNotNull();
        }
        sessions.lease(3, source(3, "b.zip")).close();
        assertThat(sessions.openCount()).isLessThanOrEqualTo(2);
    }

    @Test
    void 무효화하면_빌린_스트림은_끝까지_읽히고_다음_열기는_바뀐_원본을_새_색인으로_연다() throws Exception {
        Path zip = mount.resolve("space.zip");
        SyntheticConfluenceArchive.write(zip, options(5_000));
        MigrationSource src = source(7, "space.zip");
        String before;
        try (ConfluenceArchiveSessions.Lease lease = sessions.lease(7, src)) {
            before = lease.fingerprint();
        }
        assertThat(sessions.fingerprint(src)).isEqualTo(before);

        try (InputStream stream = blob(7, src, 0).open(0)) {
            // 같은 경로에 다른 백업(첨부 크기가 다르다)을 갈아 끼우고 무효화 — 빌린 스트림은 옛 원본으로 끝까지 읽힌다
            // (파일은 새로 써도 열린 채널은 옛 inode를 본다 — Windows는 열린 파일 덮어쓰기를 막으므로 이름을 바꿔 둔다)
            sessions.invalidate(7);
            assertThat(stream.readAllBytes()).isEqualTo(attachmentBytes(0, 2, 5_000));
        }
        Files.move(zip, mount.resolve("old.zip"));
        SyntheticConfluenceArchive.write(zip, options(7_000));
        String after = sessions.fingerprint(src);
        assertThat(after).isNotEqualTo(before);
        try (InputStream stream = blob(7, src, 0).open(0)) {
            assertThat(stream.readAllBytes()).isEqualTo(attachmentBytes(0, 2, 7_000));
        }
        assertThat(sessions.openFingerprint(7)).isEqualTo(after);
        // 옛 지문의 색인 디렉터리는 지워졌다
        try (var dirs = Files.list(tmp.resolve("staging").resolve("archive").resolve("7"))) {
            assertThat(dirs.count()).isEqualTo(1);
        }
    }
}
