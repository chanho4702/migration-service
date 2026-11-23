package com.platform.migrationservice.migration.notion.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.notion.export.NotionExportPageRef;
import com.platform.migrationservice.migration.notion.export.SyntheticNotionExport;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.source.MigrationSourcePaths;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.support.TestLedger;
import com.platform.migrationservice.wiki.WikiImportTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 노션 아카이브 색인의 원장화(2TB 기준 AC-1 — 노드 힙은 엔트리 수와 무관).
 *
 * 엔트리 수만 개짜리 합성 내보내기(3파트)로: 두 노드가 동시에 시작해도 색인은 한 번만 만들어지고, 재시작한
 * 노드는 다시 만들지 않으며, 원본 파일이 바뀌었거나 빌드하던 노드가 죽었을 때만 다시 만든다.
 */
@SpringBootTest
@ActiveProfiles("test")
class NotionArchiveIndexLedgerTest extends WikiImportTestSupport {

    @Autowired JdbcTemplate jdbc;
    @Autowired ArchiveIndexStore store;
    @Autowired MigrationSourcePaths paths;
    @Autowired MigrationJobRepository jobs;
    @Autowired MigrationSourceRepository sources;
    @Value("${platform.migration.source-dir}") String sourceDir;

    private final ObjectMapper json = new ObjectMapper();
    private Path exportDir;

    @BeforeEach
    void setUp() throws Exception {
        TestLedger.reset(jdbc);
        exportDir = Path.of(sourceDir).resolve("notion-index-" + UUID.randomUUID());
        Files.createDirectories(exportDir);
    }

    @Test
    void 두_노드가_동시에_시작해도_색인은_한_번만_만들고_재시작은_다시_만들지_않는다() throws Exception {
        SyntheticNotionExport.Expected expected = SyntheticNotionExport.seed(77).pages(12_000).fanout(20)
                .databases(0).attachmentsPerPage(1).attachmentBytes(8).parts(3).sitemap(true)
                .deflate(false).recordExpectations(false).write(exportDir);
        long entries = expected.pageCount() + expected.assetCount();
        assertThat(entries).isGreaterThanOrEqualTo(20_000);
        MigrationJob job = job();
        MigrationSource source = sources.findById(job.getId()).orElseThrow();

        NotionExportSessions nodeA = sessions("node-a");
        NotionExportSessions nodeB = sessions("node-b");
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<NotionExportSessions.Session>> results = new ArrayList<>();
            for (NotionExportSessions node : List.of(nodeA, nodeB)) {
                results.add(pool.submit(waitForSession(start, node, job.getId(), source)));
            }
            start.countDown();
            NotionExportSessions.Session a = results.get(0).get(3, TimeUnit.MINUTES);
            NotionExportSessions.Session b = results.get(1).get(3, TimeUnit.MINUTES);

            ArchiveIndexStore.IndexState state = store.read(job.getId()).orElseThrow();
            assertThat(state.state()).isEqualTo("READY");
            assertThat(state.buildCount()).isEqualTo(1);
            assertThat(store.countEntries(job.getId())).isEqualTo(entries);
            assertThat(a.summary().pages()).isEqualTo(expected.pageCount());
            assertThat(b.summary().pages()).isEqualTo(expected.pageCount());
            assertThat(b.summary().assets()).isEqualTo(expected.assetCount());

            // 색인을 만들지 않은 노드도 같은 색인으로 페이지·부모·첨부를 찾는다
            List<NotionExportPageRef> refs = new ArrayList<>();
            nodeB.scanner().forEachPage(b.archive(), b.index(), refs::add);
            assertThat(refs).hasSize((int) expected.pageCount());
            assertThat(refs.stream().filter(ref -> ref.parentId() == null).count()).isEqualTo(20);
            NotionExportPageRef deep = refs.get(refs.size() - 1);
            assertThat(b.index().page(deep.path())).isPresent();
            String assetPath = deep.path().replace(".html", "") + "/file-0.bin";
            assertThat(b.index().asset(assetPath)).isPresent();
            assertThat(b.index().asset("없는/경로.bin")).isEmpty();
        } finally {
            pool.shutdownNow();
            nodeA.closeAll();
            nodeB.closeAll();
        }

        // 재시작 — 새 노드(빈 세션 캐시)는 READY를 그대로 쓴다
        NotionExportSessions restarted = sessions("node-a");
        NotionExportSessions.Session again = restarted.lease(job.getId(), source).session();
        assertThat(again.summary().pages()).isEqualTo(expected.pageCount());
        assertThat(store.read(job.getId()).orElseThrow().buildCount()).isEqualTo(1);
        restarted.closeAll();

        // 원본 파일이 바뀌면(수정 시각·크기 지문) 다시 만든다
        Path part = expected.partFiles().get(0);
        Files.setLastModifiedTime(part, FileTime.from(Instant.now().plusSeconds(60)));
        NotionExportSessions changed = sessions("node-b");
        changed.lease(job.getId(), source).session();
        assertThat(store.read(job.getId()).orElseThrow().buildCount()).isEqualTo(2);
        assertThat(store.countEntries(job.getId())).isEqualTo(entries);
        changed.closeAll();
    }

    @Test
    void 빌드하던_노드가_죽어_lease가_끝나면_다른_노드가_이어받아_처음부터_만든다() throws Exception {
        SyntheticNotionExport.Expected expected = SyntheticNotionExport.seed(9).pages(300).fanout(10)
                .databases(0).attachmentsPerPage(1).parts(2).sitemap(false).deflate(false)
                .recordExpectations(false).write(exportDir);
        MigrationJob job = job();
        MigrationSource source = sources.findById(job.getId()).orElseThrow();

        // 죽은 노드가 반쯤 넣고 lease가 남은 상태 — 다른 노드는 물러난다
        NotionExportSessions first = sessions("node-dead");
        first.lease(job.getId(), source).session();
        first.closeAll();
        jdbc.update("UPDATE migration_archive_index SET state = 'BUILDING', owner = 'node-dead', "
                + "lease_expires_at = ?, fingerprint = ? WHERE job_id = ?",
                Timestamp.from(Instant.now().plusSeconds(120)), "0".repeat(64), job.getId());
        NotionExportSessions other = sessions("node-live");
        try {
            other.lease(job.getId(), source).session();
            throw new AssertionError("다른 노드가 빌드 중이면 물러나야 한다");
        } catch (MigrationStageException busy) {
            assertThat(busy.getCode()).isEqualTo(NotionExportSessions.INDEX_BUILDING);
            assertThat(busy.getKind()).isEqualTo(MigrationStageException.Kind.THROTTLED);
        }

        // lease가 끝나면 이어받는다 — 남은 엔트리를 지우고 다시 만든다
        jdbc.update("UPDATE migration_archive_index SET lease_expires_at = ? WHERE job_id = ?",
                Timestamp.from(Instant.now().minusSeconds(1)), job.getId());
        NotionExportSessions.Session session = other.lease(job.getId(), source).session();
        ArchiveIndexStore.IndexState state = store.read(job.getId()).orElseThrow();
        assertThat(state.state()).isEqualTo("READY");
        assertThat(state.buildCount()).isEqualTo(2);
        assertThat(store.countEntries(job.getId())).isEqualTo(expected.pageCount() + expected.assetCount());
        assertThat(session.summary().pages()).isEqualTo(expected.pageCount());
        other.closeAll();

        // 소유를 잃은 노드의 연장·마감은 0행이다(펜싱)
        assertThat(store.renew(job.getId(), "node-dead", Duration.ofMinutes(2))).isFalse();
        assertThat(store.finish(job.getId(), "node-dead", 1, 1, 0, 0, "{}")).isFalse();
    }

    @Test
    void 지원하지_않는_포맷은_한_번_실패를_기록하고_다시_훑지_않는다() throws Exception {
        SyntheticNotionExport.zip(exportDir.resolve("md.zip"), zip -> {
            try {
                zip.putNextEntry(new java.util.zip.ZipEntry("문서 0123456789abcdef0123456789abcdef.md"));
                zip.write("# 문서".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                zip.closeEntry();
            } catch (java.io.IOException exception) {
                throw new java.io.UncheckedIOException(exception);
            }
        });
        MigrationJob job = job();
        MigrationSource source = sources.findById(job.getId()).orElseThrow();
        NotionExportSessions node = sessions("node-a");
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                node.lease(job.getId(), source).session();
                throw new AssertionError("Markdown 내보내기는 거부돼야 한다");
            } catch (MigrationStageException rejected) {
                assertThat(rejected.getCode()).isEqualTo("NOTION_EXPORT_UNSUPPORTED_EXPORT_FORMAT");
                assertThat(rejected.isRetryable()).isFalse();
            }
        }
        assertThat(store.read(job.getId()).orElseThrow().buildCount()).isEqualTo(1);
        node.closeAll();
    }

    @Test
    void 빌려_간_세션은_상한을_넘겨도_닫지_않고_반납된_것부터_닫는다() throws Exception {
        // Codex 63 P1 — 상한(여기서는 1)에 닿으면 가장 오래된 세션을 닫았다. 다른 잡의 발견·첨부 스트림이 쓰는 중이어도.
        SyntheticNotionExport.seed(5).pages(30).fanout(5).databases(0).attachmentsPerPage(1).parts(1)
                .sitemap(false).deflate(false).recordExpectations(false).write(exportDir);
        MigrationJob a = job();
        MigrationJob b = job();
        MigrationSource sourceA = sources.findById(a.getId()).orElseThrow();
        MigrationSource sourceB = sources.findById(b.getId()).orElseThrow();
        NotionExportSessions node = new NotionExportSessions(paths, json, store, jdbc, () -> "node-a",
                Duration.ofMinutes(2), 1, Duration.ofMinutes(30));
        try {
            NotionExportSessions.Lease held = node.lease(a.getId(), sourceA);
            NotionExportSessions.Lease other = node.lease(b.getId(), sourceB);
            // A는 아직 빌려 간 상태 — B를 여느라 닫히지 않았다
            List<NotionExportPageRef> refs = new ArrayList<>();
            node.scanner().forEachPage(held.session().archive(), held.session().index(), refs::add);
            assertThat(refs).hasSize(30);
            NotionExportPageRef first = refs.get(0);
            try (java.io.InputStream input = held.session().archive().open(
                    held.session().index().page(first.path()).orElseThrow().locator())) {
                assertThat(input.readAllBytes()).isNotEmpty();
            }
            held.close();
            held.close(); // 두 번 반납해도 한 번만 센다
            other.close();
            // 둘 다 반납됐다 — 같은 잡을 다시 빌리면 같은 세션(다시 열지 않는다)
            try (NotionExportSessions.Lease again = node.lease(b.getId(), sourceB)) {
                assertThat(again.session()).isSameAs(other.session());
            }
        } finally {
            node.closeAll();
        }
    }

    @Test
    void 매니페스트_sha256이_어긋난_파트는_색인을_만들기_전에_거부한다() throws Exception {
        // Codex 65 P2 — 크기만 같은 손상·바꿔치기 파트를 받아들이지 않는다
        SyntheticNotionExport.Expected expected = SyntheticNotionExport.seed(6).pages(10).fanout(5).databases(0)
                .attachmentsPerPage(0).parts(1).sitemap(false).deflate(false).recordExpectations(false)
                .write(exportDir);
        Path part = expected.partFiles().get(0);
        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.NOTION_EXPORT, "workspace-sha", 1L, 11L,
                MigrationJobMode.IMPORT));
        ObjectNode config = json.createObjectNode();
        config.putObject("location").put("kind", "MOUNT")
                .putArray("parts").addObject()
                .put("path", Path.of(sourceDir).relativize(part).toString().replace('\\', '/'))
                .put("sizeBytes", Files.size(part)).put("sha256", "0".repeat(64));
        sources.save(MigrationSource.ofConfig(job.getId(), config.toString(), null));
        NotionExportSessions node = sessions("node-a");
        try {
            node.lease(job.getId(), sources.findById(job.getId()).orElseThrow());
            throw new AssertionError("sha256이 어긋나면 거부해야 한다");
        } catch (MigrationStageException rejected) {
            assertThat(rejected.getCode()).isEqualTo("NOTION_EXPORT_PART_MISMATCH");
            assertThat(rejected.isRetryable()).isFalse();
            assertThat(store.read(job.getId()).orElseThrow().state()).isEqualTo("FAILED");
        } finally {
            node.closeAll();
        }
    }

    @Test
    void 깨끗한_DB에_Flyway가_V1부터_순서대로_적용된다() {
        // V4(이 색인)는 W2~W6(V5~V7)보다 늦게 만들었지만 번호는 앞이다 — 배포 전 main에 함께 들어가 순서대로 깔린다
        List<String> versions = jdbc.queryForList(
                "SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL "
                        + "ORDER BY installed_rank", String.class);
        // 번호가 늘어도(V8 이후) 이 테스트를 고치지 않게 — 앞 여덟 개는 빈틈없이, 전체는 오름차순, V10(BE4)이 있다.
        // V9(BE1 예약)가 아직 없으면 9 자리가 빈다 — 예약 번호라 빈틈으로 보지 않는다.
        assertThat(versions).startsWith("1", "2", "3", "4", "5", "6", "7", "8").contains("10");
        assertThat(versions.stream().map(Integer::parseInt).toList()).isSorted();
        assertThat(jdbc.queryForObject("SELECT to_regclass('migration_archive_entry') IS NOT NULL", Boolean.class))
                .isTrue();
    }

    /* ── 도구 ─────────────────────────────────────────────── */

    private NotionExportSessions sessions(String owner) {
        return new NotionExportSessions(paths, json, store, jdbc, () -> owner, Duration.ofMinutes(2), 4,
                Duration.ofMinutes(30));
    }

    private static Callable<NotionExportSessions.Session> waitForSession(CountDownLatch start,
                                                                      NotionExportSessions node, long jobId,
                                                                      MigrationSource source) {
        return () -> {
            start.await();
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
            while (true) {
                try {
                    return node.lease(jobId, source).session();
                } catch (MigrationStageException busy) {
                    if (!NotionExportSessions.INDEX_BUILDING.equals(busy.getCode()) || System.nanoTime() > deadline) {
                        throw busy;
                    }
                    Thread.sleep(100);
                }
            }
        };
    }

    private MigrationJob job() {
        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.NOTION_EXPORT, "workspace-index", 1L, 11L,
                MigrationJobMode.IMPORT));
        ObjectNode config = json.createObjectNode();
        config.putObject("location").put("kind", "MOUNT")
                .put("path", Path.of(sourceDir).relativize(exportDir).toString().replace('\\', '/'));
        sources.save(MigrationSource.ofConfig(job.getId(), config.toString(), null));
        return job;
    }
}
