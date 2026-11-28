package com.platform.migrationservice.migration.blob;

import com.platform.migrationservice.fixture.synthetic.SyntheticBytes;
import com.platform.migrationservice.migration.MigrationItemIntake;
import com.platform.migrationservice.migration.discovery.DiscoveredBlob;
import com.platform.migrationservice.migration.model.MigrationItem;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.repository.MigrationItemRepository;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.support.TestLedger;
import com.platform.migrationservice.wiki.FakeWikiImportServer;
import com.platform.migrationservice.wiki.WikiImportTestSupport;
import com.platform.migrationservice.wiki.WikiUploadClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.io.InputStream;
import java.util.HashSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * W2 — 첨부 바이트 경로. 실제 HTTP 가짜 위키(업로드 세션·raw·presigned 가짜 저장소)로 끝까지 보낸다.
 * 원본은 시드 결정적 생성 스트림이라 힙에 올리지 않는다.
 */
@SpringBootTest(properties = "platform.migration.blob.verify-poll=PT0.05S")
@ActiveProfiles("test")
class BlobTransferServiceTest extends WikiImportTestSupport {

    private static final long ACTOR = 7L;

    @Autowired JdbcTemplate jdbc;
    @Autowired BlobTransferService transfer;
    @Autowired BlobLedger blobs;
    @Autowired WikiUploadClient uploads;
    @Autowired MigrationItemIntake intake;
    @Autowired MigrationJobRepository jobs;
    @Autowired MigrationItemRepository items;

    private long pageId;
    private MigrationJob job;
    private MigrationItem item;

    @BeforeEach
    void setUp() {
        TestLedger.reset(jdbc);
        wiki.reset();
        uploads.forgetInfo();
        wiki.rawMaxBytes = 1024 * 1024; // 세션 경로를 작은 파일로 태운다
        long space = wiki.putSpace("대상");
        pageId = wiki.putPage(space, "문서", "본문");
        job = jobs.save(MigrationJob.create(MigrationProvider.CONFLUENCE_ARCHIVE, "wiki.example.com", space, ACTOR,
                MigrationJobMode.IMPORT));
        item = items.save(MigrationItem.pending(job.getId(), "10001", "1", "a".repeat(64), "archive:page/10001"));
    }

    @Test
    void 수백_MB_생성_스트림을_proxy_멀티파트로_끝까지_보낸다() {
        wiki.partSizeBytes = 16L * 1024 * 1024;
        long size = 256L * 1024 * 1024 + 12_345;
        BlobTransferService.Uploaded uploaded = send("big.iso", 11, size);

        assertThat(uploaded.size()).isEqualTo(size);
        assertThat(uploaded.sha256()).isEqualTo(SyntheticBytes.sha256(11, size));
        FakeWikiImportServer.FakeSession session = wiki.sessions().get(0);
        assertThat(session.mode).isEqualTo("proxy");
        assertThat(wiki.partLog).hasSize(17);
        assertThat(wiki.page(pageId).attachment("big.iso")).get()
                .satisfies(a -> assertThat(a.checksum).isEqualTo(uploaded.sha256()));
        assertThat(blobs.parts(job.getId(), blobId("big.iso"))).hasSize(17);
        assertThat(blobs.find(job.getId(), blobId("big.iso")).orElseThrow().completed()).isTrue();
    }

    @Test
    void presigned면_저장소로_직접_보내고_위키_비밀을_싣지_않는다() {
        wiki.uploadMode = "presigned";
        BlobTransferService.Uploaded uploaded = send("p.bin", 12, 12L * 1024 * 1024 + 7);

        assertThat(wiki.sessions().get(0).mode).isEqualTo("presigned");
        assertThat(uploaded.sha256()).isEqualTo(SyntheticBytes.sha256(12, 12L * 1024 * 1024 + 7));
        // 가짜 저장소는 X-Internal-Token이 붙어 오면 거절한다 — 끝까지 갔다는 것이 곧 증거다.
        assertThat(blobs.parts(job.getId(), blobId("p.bin"))).allSatisfy(p -> assertThat(p.etag()).isNotBlank());
    }

    @Test
    void presign_저장소에_닿지_않으면_proxy로_연다() {
        wiki.uploadMode = "presigned";
        wiki.presignUnreachable = true;
        send("q.bin", 13, 6L * 1024 * 1024);

        assertThat(wiki.sessions().get(0).mode).isEqualTo("proxy");
    }

    @Test
    void 전송이_중간에_끊기면_받은_파트_다음부터_잇는다() {
        long size = 20L * 1024 * 1024 + 3;
        wiki.failAtPart = 3;
        assertThatThrownBy(() -> send("r.bin", 14, size)).isInstanceOf(MigrationStageException.class)
                .satisfies(e -> assertThat(((MigrationStageException) e).isRetryable()).isTrue());
        assertThat(wiki.partLog).hasSize(2);

        BlobTransferService.Uploaded uploaded = send("r.bin", 14, size);

        assertThat(uploaded.sha256()).isEqualTo(SyntheticBytes.sha256(14, size));
        assertThat(wiki.sessionsCreated()).isEqualTo(1);
        // 1·2번 파트는 다시 보내지 않았다.
        assertThat(wiki.partLog).hasSize(5).doesNotHaveDuplicates();
    }

    @Test
    void 저장소가_업로드를_지웠으면_같은_키로_새_세션을_열어_처음부터_보낸다() {
        long size = 15L * 1024 * 1024 + 1;
        wiki.goneAtPart = 3;
        BlobTransferService.Uploaded uploaded = send("g.bin", 15, size);

        assertThat(uploaded.sha256()).isEqualTo(SyntheticBytes.sha256(15, size));
        assertThat(wiki.sessionsCreated()).isEqualTo(2);
        assertThat(wiki.sessions().get(0).status).isEqualTo("FAILED");
        assertThat(wiki.sessions().get(1).status).isEqualTo("COMPLETED");
        assertThat(wiki.page(pageId).attachments).hasSize(1);
        assertThat(blobs.find(job.getId(), blobId("g.bin")).orElseThrow().sessionAttempts()).isEqualTo(2);
    }

    @Test
    void 소형은_raw_한_요청이고_다시_보내도_새로_쓰지_않는다() {
        BlobTransferService.Uploaded first = send("s.png", 16, 300_000);
        assertThat(first.outcome()).isEqualTo("CREATED");
        assertThat(wiki.rawUploads.get()).isEqualTo(1);
        assertThat(wiki.sessionsCreated()).isZero();

        // 원장에 끝난 행은 위키에 다시 묻지도 않는다.
        BlobTransferService.Uploaded again = send("s.png", 16, 300_000);
        assertThat(again.attachmentId()).isEqualTo(first.attachmentId());
        assertThat(wiki.rawUploads.get()).isEqualTo(1);
    }

    @Test
    void 비동기_검증_202면_COMPLETED까지_기다린다() {
        wiki.verifyAsync = true;
        BlobTransferService.Uploaded uploaded = send("v.bin", 17, 7L * 1024 * 1024);
        assertThat(uploaded.attachmentId()).isPositive();
        assertThat(wiki.sessions().get(0).status).isEqualTo("COMPLETED");
    }

    @Test
    void 반복_읽기_불가_원본은_스풀했다가_보내고_확정되면_지운다() {
        long size = 9L * 1024 * 1024;
        BlobSource once = new BlobSource() {
            boolean opened;

            @Override
            public InputStream open(long offset) {
                assertThat(opened).as("반복 불가 원본을 두 번 열면 안 된다").isFalse();
                opened = true;
                return new SyntheticBytes(18, size);
            }

            @Override
            public boolean repeatable() {
                return false;
            }
        };
        long blobId = register("o.bin", size);
        BlobTransferService.Staged staged = transfer.stage(job.getId(), blobId, once, size);
        assertThat(staged.spool()).exists();

        transfer.upload(job.getId(), blobId, ACTOR, pageId, "key:o.bin", "o.bin", staged, once, false);

        assertThat(staged.spool()).doesNotExist();
        assertThat(wiki.page(pageId).attachment("o.bin")).isPresent();
    }

    @Test
    void 상한을_넘는_원본은_받지_않는다() {
        long blobId = register("huge.bin", 100);
        assertThatThrownBy(() -> transfer.stage(job.getId(), blobId, source(19, 100), 60_000_000_000L))
                .isInstanceOfSatisfying(MigrationStageException.class,
                        e -> assertThat(e.getCode()).isEqualTo(BlobTransferService.TOO_LARGE));
    }

    @Test
    void 원본이_알려_준_크기와_실제가_달라도_재시도는_실측_크기로_보낸다() {
        long actual = 3L * 1024 * 1024 + 5;
        long blobId = register("m.bin", actual + 1000); // 원본 목록은 틀린 크기를 알려 준다
        BlobSource source = source(17, actual);
        BlobTransferService.Staged first = transfer.stage(job.getId(), blobId, source, actual + 1000);
        assertThat(first.size()).isEqualTo(actual);

        // 재시도(새 스테이징 호출) — 지문은 원장에서, 크기도 실측값이어야 한다(63 P2).
        BlobTransferService.Staged retried = transfer.stage(job.getId(), blobId, source, actual + 1000);
        assertThat(retried.size()).isEqualTo(actual);
        BlobTransferService.Uploaded uploaded = transfer.upload(job.getId(), blobId, ACTOR, pageId, "key:m.bin",
                "m.bin", retried, source, false);
        assertThat(uploaded.size()).isEqualTo(actual);
    }

    @Test
    void 파트를_다른_요청이_쓰는_중이면_세션을_버리지_않고_잠시_뒤_같은_파트를_다시_보낸다() {
        long size = 12L * 1024 * 1024 + 9;
        wiki.busyAtPart = 2;
        wiki.busyTimes.set(1);

        BlobTransferService.Uploaded uploaded = send("busy.bin", 31, size);

        assertThat(uploaded.sha256()).isEqualTo(SyntheticBytes.sha256(31, size));
        // UPLOAD_GONE과 달리 새 세션을 열지 않았다.
        assertThat(wiki.sessionsCreated()).isEqualTo(1);
        assertThat(wiki.sessions().get(0).status).isEqualTo("COMPLETED");
    }

    @Test
    void presigned_업로드가_길어지면_세션을_주기적으로_조회해_만료를_연장한다() {
        wiki.uploadMode = "presigned";
        java.time.Duration saved = BlobTransferService.presignedPoll;
        BlobTransferService.presignedPoll = java.time.Duration.ZERO;
        try {
            send("poll.bin", 32, 12L * 1024 * 1024 + 1);
        } finally {
            BlobTransferService.presignedPoll = saved;
        }
        assertThat(wiki.sessions().get(0).mode).isEqualTo("presigned");
        assertThat(wiki.sessionGets.get()).isPositive();
    }

    private BlobTransferService.Uploaded send(String filename, long seed, long size) {
        long blobId = blobs.findByKey(job.getId(), "blob:" + filename).map(BlobLedger.BlobRow::id)
                .orElseGet(() -> register(filename, size));
        BlobSource source = source(seed, size);
        BlobTransferService.Staged staged = transfer.stage(job.getId(), blobId, source, size);
        assertThat(staged.spool()).isNull();
        return transfer.upload(job.getId(), blobId, ACTOR, pageId, "key:" + filename, filename, staged, source, false);
    }

    private long register(String filename, long size) {
        intake.upsertBlobs(job.getId(), List.of(new DiscoveredBlob("10001", "blob:" + filename, "{}", filename, null,
                size, null, "1")));
        return blobId(filename);
    }

    private long blobId(String filename) {
        return blobs.findByKey(job.getId(), "blob:" + filename).orElseThrow().id();
    }

    private static BlobSource source(long seed, long size) {
        return new BlobSource() {
            @Override
            public InputStream open(long offset) {
                return new SyntheticBytes(seed, size, offset);
            }

            @Override
            public boolean repeatable() {
                return true;
            }

            @Override
            public Long size() {
                return size;
            }
        };
    }

    @SuppressWarnings("unused")
    private static HashSet<String> unique(List<String> values) {
        return new HashSet<>(values);
    }
}
