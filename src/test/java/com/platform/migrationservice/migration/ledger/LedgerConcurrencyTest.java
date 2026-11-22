package com.platform.migrationservice.migration.ledger;

import com.platform.migrationservice.migration.model.MigrationItemStatus;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationLane;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationStage;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.support.TestLedger;
import com.platform.migrationservice.wiki.WikiImportTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * W1 AC-1.1 — 여러 노드·스레드가 같은 잡을 동시에 claim해도 중복 처리 0, 집계 일관.
 * 노드 둘은 워커 id 둘로 흉내 낸다(경합은 DB의 SKIP LOCKED가 정하므로 JVM이 하나여도 같은 경로다).
 * 기본 실행은 축소판(5,000행), @Tag("scale")은 100만 행 + 지연 목표(claim p95 < 50ms, 상태 집계 p95 < 200ms).
 */
@SpringBootTest(properties = "spring.datasource.hikari.maximum-pool-size=40")
@ActiveProfiles("test")
class LedgerConcurrencyTest extends WikiImportTestSupport {

    private static final Instant NOW = Instant.parse("2026-11-22T00:00:00Z");

    @Autowired JdbcTemplate jdbc;
    @Autowired MigrationLedger ledger;
    @Autowired MigrationCounters counters;
    @Autowired MigrationJobRepository jobs;

    @BeforeEach
    void clean() {
        TestLedger.reset(jdbc);
    }

    @Test
    void 두_노드_스레드_열여섯이_동시에_집어도_중복이_없고_집계가_맞는다() throws Exception {
        Result result = run(5_000, 2, 8, 8);
        assertThat(result.duplicates()).isZero();
        assertThat(result.processed()).isEqualTo(5_000);
    }

    @Test
    @Tag("scale")
    void 백만_행_원장에서_32스레드_두_노드가_집어도_claim_p95가_50ms_미만이다() throws Exception {
        Result result = run(1_000_000, 2, 16, 32);
        assertThat(result.duplicates()).isZero();
        assertThat(result.processed()).isEqualTo(1_000_000);
        System.out.printf("AC-1.1 claim p50=%.1fms p95=%.1fms p99=%.1fms, status p95=%.1fms, throughput=%.0f items/s%n",
                result.claimP50(), result.claimP95(), result.claimP99(), result.statusP95(), result.throughput());
        assertThat(result.claimP95()).isLessThan(50.0);
        assertThat(result.statusP95()).isLessThan(200.0);
    }

    private record Result(int processed, int duplicates, double claimP50, double claimP95, double claimP99,
                          double statusP95, double throughput) {
    }

    private Result run(int items, int nodes, int threadsPerNode, int batch) throws Exception {
        MigrationJob job = jobs.save(MigrationJob.create(MigrationProvider.CONFLUENCE_DC, "load.example.com", 1L, 1L,
                MigrationJobMode.IMPORT));
        // 생성형 합성 — COPY 대신 generate_series(같은 서버 안에서 한 문장). 트리거가 집계를 맞춘다.
        jdbc.update("""
                INSERT INTO migration_item (job_id, source_key, external_object_id, source_checksum, payload_ref,
                                            stage, status, lane)
                SELECT ?, md5(g::text) || md5((g * 7)::text), 'page-' || g, repeat('a', 64), 'dc:content/' || g,
                       'EXTRACT', 'PENDING', 'META'
                  FROM generate_series(1, ?) g
                """, job.getId(), items);
        jdbc.update("ANALYZE migration_item");
        jdbc.update("UPDATE migration_job SET status = 'RUNNING', started_at = ? WHERE id = ?",
                java.sql.Timestamp.from(NOW), job.getId());

        Map<Long, AtomicInteger> seen = new ConcurrentHashMap<>();
        List<Long> claimNanos = Collections.synchronizedList(new ArrayList<>());
        List<Long> statusNanos = Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(nodes * threadsPerNode + 1);
        List<Future<?>> futures = new ArrayList<>();
        long started = System.nanoTime();
        for (int node = 0; node < nodes; node++) {
            String workerId = "node-" + node;
            for (int t = 0; t < threadsPerNode; t++) {
                futures.add(pool.submit(() -> {
                    while (true) {
                        long t0 = System.nanoTime();
                        List<ClaimedItem> claimed = ledger.claim(job.getId(), MigrationLane.META, batch, workerId,
                                NOW.plusSeconds(120), NOW);
                        claimNanos.add(System.nanoTime() - t0);
                        if (claimed.isEmpty()) {
                            return null;
                        }
                        for (ClaimedItem item : claimed) {
                            seen.computeIfAbsent(item.id(), id -> new AtomicInteger()).incrementAndGet();
                            assertThat(ledger.completeStage(job.getId(), item.id(), item.claimToken(),
                                    MigrationStage.DONE, null, NOW)).isPresent();
                        }
                    }
                }));
            }
        }
        java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
        Future<?> poller = pool.submit(() -> {
            while (!done.get()) {
                long t0 = System.nanoTime();
                counters.read(job.getId());
                statusNanos.add(System.nanoTime() - t0);
                Thread.sleep(50);
            }
            return null;
        });
        for (Future<?> future : futures) {
            future.get(30, TimeUnit.MINUTES);
        }
        double seconds = (System.nanoTime() - started) / 1e9;
        done.set(true);
        poller.get(1, TimeUnit.MINUTES);
        pool.shutdown();

        int duplicates = (int) seen.values().stream().filter(c -> c.get() > 1).count();
        MigrationCounters.Snapshot snapshot = counters.read(job.getId());
        assertThat(snapshot.count("PAGE", MigrationItemStatus.COMPLETED)).isEqualTo(items);
        assertThat(snapshot.active()).isZero();
        Long fromTable = jdbc.queryForObject(
                "SELECT count(*) FROM migration_item WHERE job_id = ? AND status = 'COMPLETED'", Long.class, job.getId());
        assertThat(fromTable).isEqualTo(items);
        return new Result(seen.size(), duplicates, percentile(claimNanos, 0.5), percentile(claimNanos, 0.95),
                percentile(claimNanos, 0.99), percentile(statusNanos, 0.95), items / seconds);
    }

    private static double percentile(List<Long> nanos, double p) {
        List<Long> sorted = new ArrayList<>(nanos);
        Collections.sort(sorted);
        if (sorted.isEmpty()) {
            return 0;
        }
        return sorted.get((int) Math.min(sorted.size() - 1, Math.floor(p * sorted.size()))) / 1e6;
    }
}
