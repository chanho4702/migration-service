package com.platform.migrationservice.migration.confluence;

import com.platform.migrationservice.migration.MigrationJobService;
import com.platform.migrationservice.migration.MigrationRecoveryService;
import com.platform.migrationservice.migration.dto.MigrationBlobRetryRequest;
import com.platform.migrationservice.migration.dto.MigrationBlobRetryResponse;
import com.platform.migrationservice.migration.blob.BlobSource;
import com.platform.migrationservice.migration.blob.BlobSourceOpener;
import com.platform.migrationservice.migration.blob.BlobTransferPort;
import com.platform.migrationservice.migration.confluence.dc.ConfluenceDcDiscoveryService;
import com.platform.migrationservice.migration.confluence.dc.DcBlobSourceOpener;
import com.platform.migrationservice.migration.confluence.restriction.FakeMigrationPrincipalResolver;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.worker.MigrationWorker;
import com.platform.migrationservice.permission.FakePermissionClient;
import com.platform.migrationservice.permission.SpaceAction;
import com.platform.migrationservice.support.TestLedger;
import com.platform.migrationservice.wiki.FakeWikiImportServer;
import com.platform.migrationservice.wiki.WikiImportTestSupport;
import com.platform.migrationservice.wiki.WikiUploadClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 첨부 하나의 예상 밖 예외가 문서 손실로 번지지 않는다(리뷰 반영) — blob 단위 재시도·데드레터, 끝난 첨부는 다시
 * 열지도 올리지도 않고 본문도 한 번만 고친다. 한글 파일명 첨부는 멱등 키가 접혀 끝까지 간다.
 */
@SpringBootTest(properties = {"platform.migration.dc.history-versions=0", "platform.migration.worker.max-attempts=3",
        "platform.migration.worker.retry-backoff=PT0S", "platform.migration.blob-retry.batch-size=1"})
@ActiveProfiles("test")
class ConfluenceDcAttachmentIsolationTest extends WikiImportTestSupport {

    private static final long ADMIN = 11L;
    private static final Instant NOW = Instant.parse("2026-11-24T09:00:00Z");
    private static final String KOREAN = "구성 도.png";

    /** 파일명 → 앞으로 터질 횟수. */
    static final Map<String, AtomicInteger> FAILURES = new ConcurrentHashMap<>();
    /** 파일명 → 원본을 실제로 연 횟수. */
    static final Map<String, AtomicInteger> OPENS = new ConcurrentHashMap<>();

    @TestConfiguration
    static class FlakyDcOpener {
        @Bean
        static BeanPostProcessor flakyDcOpenerWrapper() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof DcBlobSourceOpener real)) {
                        return bean;
                    }
                    return new BlobSourceOpener() {
                        @Override
                        public String kind() {
                            return real.kind();
                        }

                        @Override
                        public BlobSource open(Context context) {
                            BlobSource source = real.open(context);
                            String filename = context.locator().path("filename").asText();
                            return new BlobSource() {
                                @Override
                                public InputStream open(long offset) throws IOException {
                                    OPENS.computeIfAbsent(filename, k -> new AtomicInteger()).incrementAndGet();
                                    AtomicInteger left = FAILURES.get(filename);
                                    if (left != null && left.getAndDecrement() > 0) {
                                        throw new NullPointerException("원본 클라이언트 버그 대역");
                                    }
                                    return source.open(offset);
                                }

                                @Override
                                public boolean repeatable() {
                                    return source.repeatable();
                                }
                            };
                        }
                    };
                }
            };
        }
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired MigrationWorker worker;
    @Autowired MigrationJobService migrations;
    @Autowired MigrationRecoveryService recovery;
    @Autowired ConfluenceDcDiscoveryService discovery;
    @Autowired MigrationJobRepository jobs;
    @Autowired MigrationSourceRepository sources;
    @Autowired FakePermissionClient permissions;
    @Autowired FakeMigrationPrincipalResolver principals;
    @Autowired WikiUploadClient uploads;
    @Autowired com.platform.migrationservice.migration.MigrationBlobRetryService blobRetry;

    private FakeConfluenceDcServer dc;
    private long spaceId;

    @BeforeEach
    void setUp() throws Exception {
        dc = new FakeConfluenceDcServer();
        wiki.reset();
        uploads.forgetInfo();
        permissions.reset();
        principals.reset();
        TestLedger.reset(jdbc);
        FAILURES.clear();
        OPENS.clear();
        spaceId = wiki.putSpace("이관 대상");
        permissions.allow(ADMIN, spaceId, SpaceAction.ADMIN);
        dc.putPage("10001", "서비스 운영 가이드", null, "<p>본문</p>"
                + "<ac:image><ri:attachment ri:filename=\"a.png\"/></ac:image>"
                + "<ac:image><ri:attachment ri:filename=\"" + KOREAN + "\"/></ac:image>", 27, List.of(),
                List.of(FakeConfluenceDcServer.png("a.png"), FakeConfluenceDcServer.png(KOREAN),
                        FakeConfluenceDcServer.pdf("c.pdf")), FakeConfluenceDcServer.FakeRestrictions.none());
    }

    @AfterEach
    void tearDown() {
        dc.stop();
    }

    @Test
    void 한_번_터진_첨부는_대기_뒤_다시_돌고_끝난_첨부는_다시_열지도_올리지도_않으며_한글_파일명도_간다() {
        FAILURES.put(KOREAN, new AtomicInteger(1));

        MigrationJob job = run();

        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
        FakeWikiImportServer.FakePage page = wiki.pageTitled("서비스 운영 가이드");
        assertThat(page.attachments).extracting(a -> a.filename).containsExactlyInAnyOrder("a.png", KOREAN, "c.pdf");
        // 끝난 첨부(a.png)는 재claim 때 원본을 다시 열지 않았다. 터진 첨부만 한 번 더.
        assertThat(OPENS.get("a.png").get()).isEqualTo(1);
        assertThat(OPENS.get(KOREAN).get()).isEqualTo(2);
        assertThat(OPENS.get("c.pdf").get()).isEqualTo(1);
        // 위키 업로드는 첨부마다 한 번, 문서 리비전은 늘지 않았고 본문 참조 갱신도 한 번.
        assertThat(wiki.rawUploads.get()).isEqualTo(3);
        assertThat(page.revisions).hasSize(1);
        assertThat(wiki.contentReplaces.get()).isEqualTo(1);
        // 대기 재시도는 문서 항목의 시도 수를 쓰지 않았다.
        assertThat(jdbc.queryForObject("SELECT max(retry_count) FROM migration_item WHERE job_id = ?", Integer.class,
                job.getId())).isZero();
    }

    @Test
    void 계속_터지는_첨부는_그것만_데드레터가_되고_문서는_완료되며_잡은_경고와_함께_완료된다() {
        FAILURES.put(KOREAN, new AtomicInteger(99));

        MigrationJob job = run();

        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus())
                .isEqualTo(MigrationJobStatus.COMPLETED_WITH_WARNINGS);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_item WHERE job_id = ? AND status <> 'COMPLETED'",
                Long.class, job.getId())).isZero();
        assertThat(jdbc.queryForObject("SELECT status || ':' || last_error_code FROM migration_blob WHERE job_id = ? "
                + "AND filename = ?", String.class, job.getId(), KOREAN))
                .isEqualTo("DEAD_LETTER:" + BlobTransferPort.UNEXPECTED_FAILURE);
        assertThat(OPENS.get(KOREAN).get()).isEqualTo(3);
        assertThat(wiki.pageTitled("서비스 운영 가이드").attachments).extracting(a -> a.filename)
                .containsExactlyInAnyOrder("a.png", "c.pdf");
    }

    @Test
    void 데드레터_첨부를_되살리면_업로드가_끝나고_결말이_완료로_바뀌며_끝난_첨부는_다시_올리지_않는다() {
        // 두 첨부가 계속 터진다 — 배치 크기 1이라 같은 문서의 첨부가 두 배치에 나뉜다(키셋 다중 배치).
        FAILURES.put(KOREAN, new AtomicInteger(99));
        FAILURES.put("c.pdf", new AtomicInteger(99));
        MigrationJob job = run();
        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus())
                .isEqualTo(MigrationJobStatus.COMPLETED_WITH_WARNINGS);
        int uploadsBefore = wiki.rawUploads.get();
        FakeWikiImportServer.FakePage page = wiki.pageTitled("서비스 운영 가이드");
        int revisionsBefore = page.revisions.size();

        // 원본 장애가 풀렸다. 잡이 끝나며 원본 토큰은 파기됐으니 먼저 다시 넣는다.
        FAILURES.clear();
        assertThatThrownBy(() -> blobRetry.retry(ADMIN, job.getId(), new MigrationBlobRetryRequest(null, true, null)))
                .hasMessageContaining("원본 자격증명");
        recovery.replaceCredentials(ADMIN, job.getId(), "test-token");
        MigrationBlobRetryResponse response = blobRetry.retry(ADMIN, job.getId(),
                new MigrationBlobRetryRequest(null, null, BlobTransferPort.UNEXPECTED_FAILURE));

        assertThat(response.accepted()).isFalse();
        assertThat(response.affectedBlobs()).isEqualTo(2);
        assertThat(response.affectedItems()).isEqualTo(1);
        assertThat(response.jobStatus()).isEqualTo("RUNNING");
        java.util.concurrent.atomic.AtomicLong tick = new java.util.concurrent.atomic.AtomicLong(100);
        worker.drain(job.getId(), 500, () -> NOW.plusSeconds(3600 * tick.incrementAndGet()));

        assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(MigrationJobStatus.COMPLETED);
        assertThat(page.attachments).extracting(a -> a.filename).containsExactlyInAnyOrder("a.png", KOREAN, "c.pdf");
        // 되살린 둘만 올라갔다 — 끝난 a.png는 원본도 다시 열지 않고 위키에도 다시 보내지 않았다.
        assertThat(wiki.rawUploads.get() - uploadsBefore).isEqualTo(2);
        assertThat(OPENS.get("a.png").get()).isEqualTo(1);
        assertThat(page.revisions).hasSize(revisionsBefore);
        assertThat(page.content).doesNotContain("attachment:");
    }

    private MigrationJob run() {
        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.CONFLUENCE_DC, "127.0.0.1", spaceId, ADMIN,
                MigrationJobMode.IMPORT));
        sources.save(MigrationSource.of(job.getId(), dc.baseUrl(), "ENG", "test-token"));
        discovery.discover(job.getId(), NOW);
        migrations.start(ADMIN, job.getId(), NOW);
        // 대기(DEFERRED)는 ready_at을 미룬다 — 시계를 호출마다 1시간씩(부모 대기 상한보다 길게) 흘려 실제 운영처럼 다시 집히게 한다.
        java.util.concurrent.atomic.AtomicLong tick = new java.util.concurrent.atomic.AtomicLong();
        worker.drain(job.getId(), 500, () -> NOW.plusSeconds(3600 * tick.incrementAndGet()));
        return job;
    }
}
