package com.platform.migrationservice.migration;

import com.platform.migrationservice.migration.model.MigrationItem;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationPayload;
import com.platform.migrationservice.migration.model.MigrationPayloadKind;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.repository.MigrationItemRepository;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationPayloadRepository;
import com.platform.migrationservice.migration.staging.StagingVolume;
import com.platform.migrationservice.support.TestLedger;
import com.platform.migrationservice.wiki.WikiImportTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** W1 S-09 — 단계 산출물은 DB TEXT가 아니라 gzip 파일 + DB 참조, DONE이면 중간 산출물을 지운다. */
@SpringBootTest
@ActiveProfiles("test")
class MigrationPayloadStoreTest extends WikiImportTestSupport {

    @Autowired JdbcTemplate jdbc;
    @Autowired MigrationPayloadStore store;
    @Autowired MigrationPayloadRepository rows;
    @Autowired MigrationJobRepository jobs;
    @Autowired MigrationItemRepository items;
    @Autowired StagingVolume staging;

    @BeforeEach
    void clean() {
        TestLedger.reset(jdbc);
    }

    @Test
    void 본문은_gzip_파일로_쓰고_DB에는_참조와_해시만_남긴다() throws Exception {
        MigrationItem item = item();
        String body = "{\"snapshot\":\"" + "가".repeat(10_000) + "\"}";

        store.write(item.getId(), MigrationPayloadKind.SNAPSHOT, body);

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT body, storage_ref, size_bytes, checksum, job_id FROM migration_payload WHERE item_id = ?",
                item.getId());
        assertThat(row.get("body")).isNull();
        assertThat((String) row.get("storage_ref")).startsWith("payloads/" + item.getJobId() + "/");
        assertThat(((Number) row.get("job_id")).longValue()).isEqualTo(item.getJobId());
        Path file = staging.dir().resolve((String) row.get("storage_ref"));
        assertThat(Files.size(file)).isEqualTo(((Number) row.get("size_bytes")).longValue()).isLessThan(body.length());
        assertThat(row.get("checksum")).isEqualTo(MigrationPayload.sha256(body));
        assertThat(store.require(item.getId(), MigrationPayloadKind.SNAPSHOT).body()).isEqualTo(body);

        // 재실행은 같은 자리를 덮어쓴다.
        store.write(item.getId(), MigrationPayloadKind.SNAPSHOT, "{}");
        assertThat(store.require(item.getId(), MigrationPayloadKind.SNAPSHOT).body()).isEqualTo("{}");
        assertThat(rows.count()).isEqualTo(1);
    }

    @Test
    void 스테이징에_자리가_없으면_산출물을_쓰기_전에_미루고_파일도_행도_남기지_않는다() {
        MigrationItem item = item();
        // 상한 1KiB 볼륨(같은 디렉터리) — 10KiB 본문은 쓰기 전 예약에서 거절된다(72 #6).
        StagingVolume tiny = new StagingVolume(staging.dir().toString(), 1024, 1.0);
        MigrationPayloadStore small = new MigrationPayloadStore(rows, jdbc, tiny);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> small.write(item.getId(), MigrationPayloadKind.SNAPSHOT,
                        "x".repeat(10_000)))
                .isInstanceOf(com.platform.migrationservice.migration.worker.MigrationStageException.class)
                .satisfies(e -> assertThat(((com.platform.migrationservice.migration.worker.MigrationStageException) e)
                        .isDeferral()).isTrue());
        assertThat(rows.count()).isZero();
        assertThat(tiny.trackedBytes()).isZero();
        assertThat(tiny.reservedBytes()).as("거절된 예약은 남지 않는다").isZero();
    }

    @Test
    void 항목이_끝나면_중간_산출물을_지우고_마크다운은_남긴다() {
        MigrationItem item = item();
        store.write(item.getId(), MigrationPayloadKind.SNAPSHOT, "{}");
        store.write(item.getId(), MigrationPayloadKind.IR, "{}");
        store.write(item.getId(), MigrationPayloadKind.MARKDOWN, "# 문서");
        String snapshotRef = jdbc.queryForObject(
                "SELECT storage_ref FROM migration_payload WHERE item_id = ? AND kind = 'SNAPSHOT'", String.class,
                item.getId());

        store.purgeOnDone(item.getJobId(), item.getId());

        assertThat(store.read(item.getId(), MigrationPayloadKind.SNAPSHOT)).isEmpty();
        assertThat(store.read(item.getId(), MigrationPayloadKind.IR)).isEmpty();
        assertThat(store.require(item.getId(), MigrationPayloadKind.MARKDOWN).body()).isEqualTo("# 문서");
        assertThat(Files.exists(staging.dir().resolve(snapshotRef))).isFalse();

        assertThat(store.purgeJob(item.getJobId())).isEqualTo(1);
        assertThat(rows.count()).isZero();
    }

    @Test
    void 바이트는_샤드_카운터가_맞추고_잡_정리는_묶음으로_지우며_디렉터리까지_치운다() throws Exception {
        // Codex 64 #8 — 정비 루프의 산출물 행 전체 sum을 카운터(V10 트리거)로, purgeJob은 상수 메모리 묶음 삭제로
        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.CONFLUENCE_DC, "x", 1L, 1L,
                MigrationJobMode.IMPORT));
        int count = MigrationPayloadStore.PURGE_BATCH + 7;
        for (int index = 0; index < count; index++) {
            MigrationItem item = items.save(MigrationItem.pending(job.getId(), "p" + index, "1", "a".repeat(64),
                    "dc:content/p" + index));
            store.write(job.getId(), item.getId(), MigrationPayloadKind.MARKDOWN, "# 문서 " + index);
        }
        long expected = jdbc.queryForObject("SELECT sum(size_bytes) FROM migration_payload WHERE job_id = ?", Long.class,
                job.getId());
        assertThat(jdbc.queryForObject("SELECT sum(bytes) FROM migration_payload_usage WHERE job_id = ?", Long.class,
                job.getId())).isEqualTo(expected);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM migration_payload_usage WHERE job_id = ?", Long.class,
                job.getId())).isEqualTo(16);

        // 덮어쓰기도 차이만큼 맞춘다
        MigrationItem first = items.findByJobIdAndStatusOrderByIdAsc(job.getId(),
                com.platform.migrationservice.migration.model.MigrationItemStatus.PENDING).get(0);
        long before = jdbc.queryForObject("SELECT size_bytes FROM migration_payload WHERE item_id = ?", Long.class,
                first.getId());
        store.write(job.getId(), first.getId(), MigrationPayloadKind.MARKDOWN, "가".repeat(50_000));
        long after = jdbc.queryForObject("SELECT size_bytes FROM migration_payload WHERE item_id = ?", Long.class,
                first.getId());
        assertThat(jdbc.queryForObject("SELECT sum(bytes) FROM migration_payload_usage WHERE job_id = ?", Long.class,
                job.getId())).isEqualTo(expected - before + after);

        assertThat(store.purgeJob(job.getId())).isEqualTo(count);
        assertThat(rows.count()).isZero();
        assertThat(jdbc.queryForObject("SELECT sum(bytes) FROM migration_payload_usage WHERE job_id = ?", Long.class,
                job.getId())).isZero();
        assertThat(Files.exists(staging.dir().resolve("payloads").resolve(String.valueOf(job.getId())))).isFalse();
    }

    @Test
    void V3_이전의_인라인_본문도_그대로_읽힌다() {
        MigrationItem item = item();
        rows.saveAndFlush(MigrationPayload.of(item.getId(), MigrationPayloadKind.IR, "{\"legacy\":true}"));

        assertThat(store.require(item.getId(), MigrationPayloadKind.IR).body()).isEqualTo("{\"legacy\":true}");
    }

    private MigrationItem item() {
        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.CONFLUENCE_DC, "x", 1L, 1L,
                MigrationJobMode.IMPORT));
        return items.save(MigrationItem.pending(job.getId(), "10001", "1", "a".repeat(64), "dc:content/10001"));
    }
}
