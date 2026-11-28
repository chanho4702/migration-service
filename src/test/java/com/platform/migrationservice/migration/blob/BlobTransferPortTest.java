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
import com.platform.migrationservice.wiki.WikiImportTestSupport;
import com.platform.migrationservice.wiki.WikiUploadClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.io.InputStream;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * W2 통합 포트 — locator 종류로 opener를 골라 스테이징·업로드를 한 길로 태운다. 아카이브·노션·S3 opener가
 * 붙을 자리를 테스트 opener({@code SYNTH}, 한 번만 읽히는 스트림)로 검증한다.
 */
@SpringBootTest(properties = "platform.migration.worker.max-attempts=3")
@ActiveProfiles("test")
class BlobTransferPortTest extends WikiImportTestSupport {

    private static final long ACTOR = 7L;
    static final AtomicInteger OPENS = new AtomicInteger();
    static final AtomicInteger BOOMS = new AtomicInteger();

    @TestConfiguration
    static class SynthOpenerConfig {
        @Bean
        BlobSourceOpener synthOpener() {
            return new BlobSourceOpener() {
                @Override
                public String kind() {
                    return "SYNTH";
                }

                @Override
                public BlobSource open(Context context) {
                    long seed = context.locator().path("seed").asLong();
                    long size = context.locator().path("size").asLong();
                    return new BlobSource() {
                        @Override
                        public InputStream open(long offset) {
                            OPENS.incrementAndGet();
                            return new SyntheticBytes(seed, size, offset);
                        }

                        @Override
                        public boolean repeatable() {
                            return false; // 노션 URL처럼 — 엔진이 스풀한다
                        }
                    };
                }
            };
        }

        /** 읽을 때마다 예상 밖 예외(NPE·SDK 오류 대역). */
        @Bean
        BlobSourceOpener boomOpener() {
            return new BlobSourceOpener() {
                @Override
                public String kind() {
                    return "BOOM";
                }

                @Override
                public BlobSource open(Context context) {
                    return new BlobSource() {
                        @Override
                        public InputStream open(long offset) {
                            BOOMS.incrementAndGet();
                            throw new IllegalStateException("원본 SDK가 터졌다");
                        }

                        @Override
                        public boolean repeatable() {
                            return false;
                        }
                    };
                }
            };
        }
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired BlobTransferService transfer;
    @Autowired com.platform.migrationservice.migration.ledger.LeaseHeartbeat heartbeat;
    @Autowired BlobSpoolSweeper sweeper;
    @Autowired com.platform.migrationservice.migration.staging.StagingVolume staging;
    @Autowired BlobTransferPort port;
    @Autowired BlobLedger blobs;
    @Autowired WikiUploadClient uploads;
    @Autowired MigrationItemIntake intake;
    @Autowired MigrationJobRepository jobs;
    @Autowired MigrationItemRepository items;

    private long pageId;
    private MigrationJob job;

    @BeforeEach
    void setUp() {
        TestLedger.reset(jdbc);
        wiki.reset();
        uploads.forgetInfo();
        OPENS.set(0);
        BOOMS.set(0);
        long space = wiki.putSpace("대상");
        pageId = wiki.putPage(space, "문서", "본문");
        job = jobs.save(MigrationJob.create(MigrationProvider.NOTION, "ws-1", space, ACTOR, MigrationJobMode.IMPORT));
        items.save(MigrationItem.pending(job.getId(), "p1", "1", "a".repeat(64), "notion:page/p1"));
    }

    @Test
    void locator_종류로_opener를_골라_스풀하고_업로드하며_다시_불러도_원본을_다시_읽지_않는다() {
        long size = 3L * 1024 * 1024 + 11;
        long blobId = register("a.bin", "{\"kind\":\"SYNTH\",\"seed\":21,\"size\":" + size + "}", size);

        BlobTransferService.Staged staged = port.stage(job.getId(), blobId);
        assertThat(staged.spool()).isNotNull();
        assertThat(staged.sha256()).isEqualTo(SyntheticBytes.sha256(21, size));

        BlobTransferService.Uploaded uploaded = port.upload(job.getId(), blobId, ACTOR, pageId, "notion:ws-1:file:a",
                false);
        assertThat(uploaded.sha256()).isEqualTo(SyntheticBytes.sha256(21, size));
        assertThat(wiki.page(pageId).attachment("a.bin")).isPresent();
        // 스풀이 남아 있었으니 원본은 한 번만 열렸다. 끝난 blob은 원장 결과를 그대로 돌려준다.
        assertThat(OPENS.get()).isEqualTo(1);
        assertThat(port.transfer(job.getId(), blobId, ACTOR, pageId, "notion:ws-1:file:a", false).attachmentId())
                .isEqualTo(uploaded.attachmentId());
        assertThat(OPENS.get()).isEqualTo(1);
    }

    @Test
    void 열_전략이_없는_locator는_그_첨부만_비재시도_실패다() {
        long blobId = register("b.bin", "{\"kind\":\"S3\",\"uri\":\"s3://x/y\"}", 10);

        assertThat(port.supports("S3")).isFalse();
        assertThat(port.supports("confluence_dc")).isTrue();
        assertThatThrownBy(() -> port.stage(job.getId(), blobId)).isInstanceOf(MigrationStageException.class)
                .satisfies(e -> {
                    assertThat(((MigrationStageException) e).isRetryable()).isFalse();
                    assertThat(((MigrationStageException) e).getCode()).isEqualTo(BlobTransferPort.UNSUPPORTED);
                });
    }

    @Test
    void 같은_종류를_여는_전략이_둘이면_기동이_실패한다() {
        BlobSourceOpener a = new BlobSourceOpener() {
            public String kind() { return "X"; }
            public BlobSource open(Context c) { return null; }
        };
        BlobSourceOpener b = new BlobSourceOpener() {
            public String kind() { return "x"; }
            public BlobSource open(Context c) { return null; }
        };
        assertThatThrownBy(() -> new BlobTransferPort(null, null, null, null, null, null, List.of(a, b)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 예상_밖_예외는_첨부_단위로_세어_상한_전에는_대기_재시도이고_상한이면_그_첨부만_데드레터다() {
        long blobId = register("boom.bin", "{\"kind\":\"BOOM\"}", 100);

        for (int attempt = 1; attempt <= 2; attempt++) {
            assertThatThrownBy(() -> port.stage(job.getId(), blobId)).isInstanceOf(MigrationStageException.class)
                    .satisfies(e -> {
                        MigrationStageException failure = (MigrationStageException) e;
                        // DEFERRED는 문서 항목의 시도 수를 쓰지 않는다 — 첨부 하나 때문에 문서가 데드레터로 가지 않는다.
                        assertThat(failure.getKind()).isEqualTo(MigrationStageException.Kind.DEFERRED);
                        assertThat(failure.getCode()).isEqualTo(BlobTransferPort.UNEXPECTED_RETRY);
                    });
        }
        assertThatThrownBy(() -> port.stage(job.getId(), blobId)).isInstanceOf(MigrationStageException.class)
                .satisfies(e -> {
                    assertThat(((MigrationStageException) e).getKind()).isEqualTo(MigrationStageException.Kind.PERMANENT);
                    assertThat(((MigrationStageException) e).getCode()).isEqualTo(BlobTransferPort.UNEXPECTED_FAILURE);
                });
        BlobLedger.BlobRow row = blobs.find(job.getId(), blobId).orElseThrow();
        assertThat(row.status()).isEqualTo("DEAD_LETTER");
        assertThat(BOOMS.get()).isEqualTo(3);
    }

    @Test
    void 헤더_규칙을_어긴_멱등_키는_재시도하지_않는_실패다() {
        long size = 1024;
        long blobId = register("k.bin", "{\"kind\":\"SYNTH\",\"seed\":3,\"size\":" + size + "}", size);
        BlobTransferService.Staged staged = port.stage(job.getId(), blobId);

        assertThatThrownBy(() -> transfer.upload(job.getId(), blobId, ACTOR, pageId, "notion:ws-1:file:한글", "k.bin",
                staged, null, false)).isInstanceOf(MigrationStageException.class)
                .satisfies(e -> {
                    assertThat(((MigrationStageException) e).isRetryable()).isFalse();
                    assertThat(((MigrationStageException) e).getCode())
                            .isEqualTo(com.platform.migrationservice.wiki.WikiUploadClient.INVALID_IMPORT_KEY);
                });
    }

    @Test
    void 델타에서_같은_키의_원본_버전이_바뀌면_끝난_첨부도_다시_연다() {
        long size = 2048;
        String locator = "{\"kind\":\"SYNTH\",\"seed\":5,\"size\":" + size + "}";
        long blobId = register("v.bin", locator, size);
        port.transfer(job.getId(), blobId, ACTOR, pageId, "notion:ws-1:file:v", false);
        assertThat(blobs.find(job.getId(), blobId).orElseThrow().completed()).isTrue();

        // 같은 버전으로 다시 담으면 그대로 끝난 상태.
        intake.upsertBlobs(job.getId(), List.of(new DiscoveredBlob("p1", "blob:v.bin", locator, "v.bin", null,
                size, null, "1")));
        assertThat(blobs.find(job.getId(), blobId).orElseThrow().completed()).isTrue();

        // 원본이 새 버전을 알려 주면 다시 옮길 대상이 된다(지문도 비운다).
        intake.upsertBlobs(job.getId(), List.of(new DiscoveredBlob("p1", "blob:v.bin", locator, "v.bin", null,
                size, null, "2")));
        BlobLedger.BlobRow reopened = blobs.find(job.getId(), blobId).orElseThrow();
        assertThat(reopened.status()).isEqualTo("PENDING");
        assertThat(reopened.actualSha256()).isNull();
        assertThat(reopened.targetAttachmentId()).as("같은 위키 첨부의 새 버전으로 올린다").isNotNull();
    }

    @Test
    void 부모_항목_점유를_잃은_노드의_늦은_blob_쓰기는_0건으로_멈춘다() {
        long size = 4096;
        long blobId = register("f.bin", "{\"kind\":\"SYNTH\",\"seed\":8,\"size\":" + size + "}", size);
        long itemId = jdbc.queryForObject("SELECT item_id FROM migration_blob WHERE job_id = ? AND id = ?", Long.class,
                job.getId(), blobId);
        claim(itemId, "new-owner");
        try {
            BlobFence.set(job.getId(), itemId, "old-owner");
            assertThatThrownBy(() -> port.stage(job.getId(), blobId)).isInstanceOf(MigrationStageException.class)
                    .satisfies(e -> assertThat(((MigrationStageException) e).getCode()).isEqualTo(BlobFence.LOST));
            assertThat(blobs.find(job.getId(), blobId).orElseThrow().actualSha256()).as("새 소유자 상태를 덮지 않았다")
                    .isNull();

            BlobFence.set(job.getId(), itemId, "new-owner");
            assertThat(port.stage(job.getId(), blobId).sha256()).isEqualTo(SyntheticBytes.sha256(8, size));
        } finally {
            BlobFence.clear();
        }
    }

    @Test
    void 배치로_집어_차례를_기다리는_항목도_하트비트가_lease를_늘리고_잃어도_스레드를_깨우지_않는다() {
        long itemId = jdbc.queryForObject("SELECT id FROM migration_item WHERE job_id = ? LIMIT 1", Long.class,
                job.getId());
        claim(itemId, "tok-1");
        var queued = heartbeat.holdQueued("migration_item", job.getId(), itemId, "tok-1");
        java.time.Instant until = java.time.Instant.now().plusSeconds(3600);
        heartbeat.beat(until);
        assertThat(jdbc.queryForObject("SELECT lease_expires_at > now() + interval '30 minutes' FROM migration_item "
                + "WHERE job_id = ? AND id = ?", Boolean.class, job.getId(), itemId)).isTrue();

        // 다른 노드가 회수했다 — 기다리던 점유는 잃은 것으로 표시되지만 지금 스레드는 깨우지 않는다.
        claim(itemId, "tok-2");
        heartbeat.beat(until);
        assertThat(queued.isLost()).isTrue();
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
        queued.close();
    }

    @Test
    void 스풀_청소는_끝난_첨부와_죽은_쓰기와_끝난_잡을_지우고_진행_중인_것은_남긴다() throws Exception {
        long open = register("open.bin", "{\"kind\":\"SYNTH\",\"seed\":1,\"size\":10}", 10);
        long done = register("done.bin", "{\"kind\":\"SYNTH\",\"seed\":2,\"size\":10}", 10);
        jdbc.update("UPDATE migration_blob SET status = 'DEAD_LETTER', dead_lettered_at = now(), last_error_code = 'X' "
                + "WHERE job_id = ? AND id = ?", job.getId(), done);
        java.nio.file.Path dir = staging.dir().resolve("blobs").resolve(String.valueOf(job.getId()));
        java.nio.file.Files.createDirectories(dir);
        java.nio.file.Path openSpool = java.nio.file.Files.write(dir.resolve(open + ".bin"), new byte[100]);
        java.nio.file.Path doneSpool = java.nio.file.Files.write(dir.resolve(done + ".bin"), new byte[200]);
        java.nio.file.Path freshPart = java.nio.file.Files.write(dir.resolve("777.bin.part"), new byte[30]);
        java.nio.file.Path stalePart = java.nio.file.Files.write(dir.resolve("778.bin.part"), new byte[40]);
        java.nio.file.Files.setLastModifiedTime(stalePart,
                java.nio.file.attribute.FileTime.from(java.time.Instant.now().minusSeconds(3600)));
        // 끝난 잡의 디렉터리는 통째로.
        MigrationJob finished = jobs.save(MigrationJob.create(MigrationProvider.NOTION, "ws-2", 1L, ACTOR,
                MigrationJobMode.IMPORT));
        jdbc.update("UPDATE migration_job SET status = 'CANCELLED', completed_at = now(), started_at = now() WHERE id = ?",
                finished.getId());
        java.nio.file.Path finishedDir = staging.dir().resolve("blobs").resolve(String.valueOf(finished.getId()));
        java.nio.file.Files.createDirectories(finishedDir);
        java.nio.file.Files.write(finishedDir.resolve("5.bin"), new byte[50]);
        jdbc.update("UPDATE migration_job SET status = 'RUNNING', started_at = now() WHERE id = ?", job.getId());

        BlobSpoolSweeper.Result result = sweeper.sweep(java.time.Instant.now());

        assertThat(openSpool).exists();
        assertThat(freshPart).exists();
        assertThat(doneSpool).doesNotExist();
        assertThat(stalePart).doesNotExist();
        assertThat(finishedDir).doesNotExist();
        assertThat(result.remainingBytes()).isGreaterThanOrEqualTo(130);
        assertThat(result.deletedBytes()).as("다른 테스트가 남긴 끝난 잡 스풀도 함께 지워질 수 있다").isGreaterThanOrEqualTo(200 + 40 + 50);
        java.nio.file.Files.deleteIfExists(openSpool);
        java.nio.file.Files.deleteIfExists(freshPart);
    }

    @Test
    void 스테이징은_쓰기_전에_자리를_잡고_상한을_넘는_예약은_거절한다() {
        var volume = new com.platform.migrationservice.migration.staging.StagingVolume(
                staging.dir().toString(), 100, 1.0, 0, 0); // 제어 몫 0 — 첨부 예약 규칙만 본다
        assertThat(volume.tryReserve(60)).isTrue();
        assertThat(volume.tryReserve(50)).as("추적 0 + 예약 60 + 50 > 100").isFalse();
        assertThat(volume.usage().usedBytes()).isEqualTo(60);
        volume.release(60);
        volume.track(30);
        assertThat(volume.tryReserve(70)).isTrue();
        assertThat(volume.tryReserve(1)).isFalse();
    }

    @Test
    void 첨부가_머리_몫을_뺀_데까지_차도_제어_산출물은_머리_몫으로_쓰고_그_너머는_역압한다() {
        var volume = new com.platform.migrationservice.migration.staging.StagingVolume(
                staging.dir().toString(), 1000, 1.0, 0.1, 0); // 머리 몫 100
        assertThat(volume.controlHeadroom()).isEqualTo(100);
        assertThat(volume.tryReserve(900)).isTrue();
        assertThat(volume.tryReserve(1)).as("첨부는 머리 몫에 들어가지 못한다").isFalse();
        assertThat(volume.acceptsBytes()).as("첨부·새 항목 claim도 멈춘다").isFalse();
        assertThat(volume.tryReserveControl(100)).as("제어 산출물은 머리 몫을 쓴다").isTrue();
        assertThat(volume.tryReserveControl(1)).as("머리 몫까지 넘으면 역압").isFalse();
        // 기본: 비율 5%와 최소 256MiB 중 큰 값, 상한의 절반 이하.
        assertThat(new com.platform.migrationservice.migration.staging.StagingVolume(staging.dir().toString(),
                10L << 30, 0.9).controlHeadroom()).isEqualTo(512L << 20);
        assertThat(new com.platform.migrationservice.migration.staging.StagingVolume(staging.dir().toString(),
                100L << 20, 0.9).controlHeadroom()).isEqualTo(50L << 20);
    }

    private void claim(long itemId, String token) {
        jdbc.update("""
                UPDATE migration_item SET status = 'RUNNING', claimed_by = 'test', claim_token = ?,
                       lease_expires_at = now() + interval '2 minutes'
                 WHERE job_id = ? AND id = ?
                """, token, job.getId(), itemId);
    }

    private long register(String filename, String locator, long size) {
        intake.upsertBlobs(job.getId(), List.of(new DiscoveredBlob("p1", "blob:" + filename, locator, filename, null,
                size, null, "1")));
        return blobs.findByKey(job.getId(), "blob:" + filename).orElseThrow().id();
    }
}
