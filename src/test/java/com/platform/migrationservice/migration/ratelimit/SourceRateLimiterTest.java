package com.platform.migrationservice.migration.ratelimit;

import com.platform.migrationservice.migration.worker.MigrationMetrics;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.support.TestLedger;
import com.platform.migrationservice.wiki.WikiImportTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** W1 §C-5 — 원본별 공유 예산(노드 분할 토큰 버킷)·공유 일시정지·AIMD·Retry-After. */
@SpringBootTest
@ActiveProfiles("test")
class SourceRateLimiterTest extends WikiImportTestSupport {

    @Autowired JdbcTemplate jdbc;
    @Autowired SourceRateLimiter limiter;
    @Autowired MigrationMetrics metrics;

    @BeforeEach
    void clean() {
        TestLedger.reset(jdbc);
    }

    @Test
    void 예산을_넘겨_보내지_않는다() {
        limiter.setBudget("test:budget", 20.0);
        long started = System.nanoTime();
        for (int i = 0; i < 30; i++) {
            limiter.acquire("test:budget", 1000, "T");
        }
        double seconds = (System.nanoTime() - started) / 1e9;
        // 토큰 1개로 시작해 초당 20개 — 30번이면 최소 1.45초.
        assertThat(seconds).isGreaterThan(1.3);
    }

    @Test
    void 한_노드가_받은_429는_다른_노드도_함께_쉬게_하고_계수를_반으로_줄인다() {
        SourceRateLimiter otherNode = new SourceRateLimiter(jdbc, metrics, Duration.ofMinutes(2));
        Duration pause = limiter.onThrottled("test:shared", 20, Duration.ofSeconds(10), 429);

        assertThat(pause).isBetween(Duration.ofSeconds(10), Duration.ofSeconds(12));
        assertThatThrownBy(() -> otherNode.acquire("test:shared", 20, "DC_THROTTLED"))
                .isInstanceOfSatisfying(MigrationStageException.class, e -> {
                    assertThat(e.getKind()).isEqualTo(MigrationStageException.Kind.THROTTLED);
                    assertThat(e.getRetryAfter()).isGreaterThan(Duration.ofSeconds(5));
                    assertThat(e.isDeferral()).isTrue();
                });
        assertThat(limiter.rateFactor("test:shared")).isEqualTo(0.5);
        assertThat(limiter.pausedUntil("test:shared")).isAfter(Instant.now());
    }

    @Test
    void 활성_노드_수로_예산을_나눈다() {
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update("INSERT INTO migration_node VALUES ('a', ?, ?), ('b', ?, ?), ('c', ?, ?)",
                now, now, now, now, now, now);
        SourceRateLimiter fresh = new SourceRateLimiter(jdbc, metrics, Duration.ofMinutes(2));
        assertThat(fresh.nodes()).isEqualTo(3);
    }

    @Test
    void Retry_After는_초와_HTTP_날짜를_모두_읽는다() {
        Instant now = Instant.parse("2026-11-22T00:00:00Z");
        assertThat(RetryAfter.parse(Optional.of("7"), now)).isEqualTo(Duration.ofSeconds(7));
        assertThat(RetryAfter.parse(Optional.of("Sun, 22 Nov 2026 00:00:30 GMT"), now))
                .isEqualTo(Duration.ofSeconds(30));
        assertThat(RetryAfter.parse(Optional.of("999999"), now)).isEqualTo(Duration.ofHours(1));
        assertThat(RetryAfter.parse(Optional.empty(), now)).isNull();
    }
}
