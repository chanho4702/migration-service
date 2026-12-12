package com.platform.migrationservice.migration.ratelimit;

import com.platform.migrationservice.migration.worker.MigrationMetrics;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 원본별 공유 속도 제한(10_planner_spec §C-5, D-06 — Redis 없이 PostgreSQL).
 *
 * <ul>
 *   <li><b>노드 분할 토큰 버킷</b>: 각 노드는 {@code 예산 × rate_factor ÷ 활성 노드 수}의 로컬 버킷을 쓴다.
 *       활성 노드 수는 {@code migration_node} 하트비트에서 센다.</li>
 *   <li><b>공유 일시정지</b>: 429·503을 받은 노드가 {@code migration_source_throttle.paused_until}에
 *       Retry-After를 적고, 모든 노드가 5초마다 읽어 멈춘다.</li>
 *   <li><b>AIMD</b>: 429면 ×0.5, 지연(단기 EWMA)이 기준(장기 EWMA)의 2배를 넘으면 ×0.8, 성공이 이어지면
 *       분당 +5%(하한 10%·상한 100%).</li>
 * </ul>
 * 오래 기다려야 하면 워커 스레드를 재우지 않고 {@link MigrationStageException#throttled}를 던진다 —
 * 항목은 시도 횟수를 소모하지 않고 미뤄지고, 스레드는 다른 잡·풀의 일을 집는다.
 */
@Component
@Slf4j
public class SourceRateLimiter {

    /** 이보다 오래 기다려야 하면 스레드를 재우지 않고 항목을 미룬다. */
    static final Duration MAX_INLINE_WAIT = Duration.ofSeconds(2);
    private static final Duration REFRESH = Duration.ofSeconds(5);
    private static final double FACTOR_MIN = 0.1;

    private final JdbcTemplate jdbc;
    private final MigrationMetrics metrics;
    private final Duration nodeTtl;
    private final Map<String, State> states = new ConcurrentHashMap<>();
    private volatile Clock clock = Clock.systemUTC();
    private volatile long nodesCachedAt;
    private volatile int nodes = 1;

    public SourceRateLimiter(JdbcTemplate jdbc, MigrationMetrics metrics,
                             @Value("${platform.migration.node-ttl:PT2M}") Duration nodeTtl) {
        this.jdbc = jdbc;
        this.metrics = metrics;
        this.nodeTtl = nodeTtl;
    }

    /** 테스트가 시계를 바꿔 끼운다. */
    void useClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * 요청 하나를 보낼 허락을 받는다. 짧게 기다릴 수 있으면 기다리고, 아니면 THROTTLED로 던진다.
     *
     * @param defaultBudget 관리자가 예산을 정하지 않았을 때의 초당 요청 수
     */
    public void acquire(String sourceRef, double defaultBudget, String throttledCode) {
        State state = state(sourceRef, defaultBudget);
        Duration wait = state.reserve(clock.instant(), nodes());
        if (wait.isZero()) {
            return;
        }
        if (wait.compareTo(MAX_INLINE_WAIT) > 0) {
            state.release();
            throw MigrationStageException.throttled(throttledCode, jitter(wait));
        }
        metrics.throttled(sourceRef, wait);
        try {
            Thread.sleep(wait.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw MigrationStageException.throttled(throttledCode, wait);
        }
    }

    /**
     * 우리 쪽 예산을 기다리는 시간이면 {@code maxWait}까지 그 자리에서 기다린다. 일감 하나에 요청이 여럿이라, 예산이 작을 때
     * 매번 미루면 첫 요청만 되풀이하고 끝나지 않는다. 원본이 쉬라고 한 시간(429·503)은 {@link #acquire}처럼 미룬다.
     */
    public void acquireWithin(String sourceRef, double defaultBudget, String throttledCode, Duration maxWait) {
        State state = state(sourceRef, defaultBudget);
        if (!state.pausedFor(clock.instant()).isZero()) {
            acquire(sourceRef, defaultBudget, throttledCode);
            return;
        }
        Duration wait = state.reserve(clock.instant(), nodes());
        if (wait.isZero()) {
            return;
        }
        if (wait.compareTo(maxWait) > 0) {
            state.release();
            throw MigrationStageException.throttled(throttledCode, jitter(wait));
        }
        metrics.throttled(sourceRef, wait);
        try {
            Thread.sleep(wait.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw MigrationStageException.throttled(throttledCode, wait);
        }
        // 기다리는 사이 원본이 쉬라고 했으면 보내지 않는다
        Duration paused = state(sourceRef, defaultBudget).pausedFor(clock.instant());
        if (!paused.isZero()) {
            state.release();
            throw MigrationStageException.throttled(throttledCode, jitter(paused));
        }
    }

    /** 429·503(또는 연결 실패) — 모든 노드에 일시정지를 알리고 계수를 반으로. */
    public Duration onThrottled(String sourceRef, double defaultBudget, Duration retryAfter, int status) {
        State state = state(sourceRef, defaultBudget);
        Duration pause = retryAfter == null ? state.nextBackoff() : retryAfter;
        Instant until = clock.instant().plus(pause);
        double factor = state.decrease(0.5, until);
        jdbc.update("""
                INSERT INTO migration_source_throttle AS t (source_ref, paused_until, rate_factor, last_status, updated_at)
                VALUES (?, ?, ?, ?, now())
                ON CONFLICT (source_ref) DO UPDATE
                   SET paused_until = GREATEST(COALESCE(t.paused_until, EXCLUDED.paused_until), EXCLUDED.paused_until),
                       rate_factor = LEAST(t.rate_factor, EXCLUDED.rate_factor),
                       last_status = EXCLUDED.last_status, updated_at = now()
                """, sourceRef, Timestamp.from(until), factor, status);
        metrics.throttled(sourceRef, pause);
        log.warn("원본이 속도를 제한했다 — {}초 쉰다: source={} status={} factor={}",
                pause.toSeconds(), sourceRef, status, String.format("%.2f", factor));
        return jitter(pause);
    }

    /** 성공 응답 — 지연을 기록하고, 조건이 되면 계수를 올리거나(+5%/분) 내린다(지연 2배 ×0.8). */
    public void onSuccess(String sourceRef, double defaultBudget, Duration latency) {
        State state = state(sourceRef, defaultBudget);
        Double changed = state.observe(clock.instant(), latency);
        if (changed != null) {
            jdbc.update("""
                    INSERT INTO migration_source_throttle AS t (source_ref, rate_factor, updated_at) VALUES (?, ?, now())
                    ON CONFLICT (source_ref) DO UPDATE SET rate_factor = EXCLUDED.rate_factor, updated_at = now()
                    """, sourceRef, changed);
        }
    }

    /** 관리자가 정한 원본 예산(초당 요청). null이면 기본값으로 되돌린다. */
    public void setBudget(String sourceRef, Double budgetRps) {
        jdbc.update("""
                INSERT INTO migration_source_throttle AS t (source_ref, budget_rps, updated_at) VALUES (?, ?, now())
                ON CONFLICT (source_ref) DO UPDATE SET budget_rps = EXCLUDED.budget_rps, updated_at = now()
                """, sourceRef, budgetRps);
        states.remove(sourceRef);
    }

    /** 상태 API — 지금 이 원본이 쉬는 중이면 언제까지. */
    public Instant pausedUntil(String sourceRef) {
        List<Timestamp> rows = jdbc.queryForList(
                "SELECT paused_until FROM migration_source_throttle WHERE source_ref = ?", Timestamp.class, sourceRef);
        if (rows.isEmpty() || rows.get(0) == null) {
            return null;
        }
        Instant until = rows.get(0).toInstant();
        return until.isAfter(clock.instant()) ? until : null;
    }

    public Double rateFactor(String sourceRef) {
        List<Double> rows = jdbc.queryForList(
                "SELECT rate_factor FROM migration_source_throttle WHERE source_ref = ?", Double.class, sourceRef);
        return rows.isEmpty() ? null : rows.get(0);
    }

    int nodes() {
        long now = System.nanoTime();
        if (now - nodesCachedAt > REFRESH.toNanos()) {
            Integer count = jdbc.queryForObject(
                    "SELECT count(*) FROM migration_node WHERE heartbeat_at > ?", Integer.class,
                    Timestamp.from(clock.instant().minus(nodeTtl)));
            nodes = count == null || count < 1 ? 1 : count;
            nodesCachedAt = now;
        }
        return nodes;
    }

    private State state(String sourceRef, double defaultBudget) {
        State state = states.computeIfAbsent(sourceRef, ref -> new State(ref, defaultBudget));
        state.refresh(jdbc, clock.instant());
        return state;
    }

    /** full jitter의 변형 — Retry-After는 최소 대기라 그 위에 최대 20%를 더한다(여러 노드가 같은 순간 몰리지 않게). */
    static Duration jitter(Duration base) {
        long millis = base.toMillis();
        long extra = millis <= 0 ? 0 : ThreadLocalRandom.current().nextLong(millis / 5 + 1);
        return Duration.ofMillis(millis + extra);
    }

    /** 원본 하나의 로컬 상태. */
    static final class State {
        private final String sourceRef;
        private final double defaultBudget;
        private double budget;
        private double factor = 1.0;
        private Instant pausedUntil;
        private long refreshedAt;
        private double tokens;
        private Instant lastRefill;
        private double shortLatencyMs = -1;
        private double longLatencyMs = -1;
        private Instant lastAdjust = Instant.EPOCH;
        private int backoffStep;

        State(String sourceRef, double defaultBudget) {
            this.sourceRef = sourceRef;
            this.defaultBudget = defaultBudget;
            this.budget = defaultBudget;
            this.tokens = 1;
        }

        synchronized void refresh(JdbcTemplate jdbc, Instant now) {
            long nanos = System.nanoTime();
            if (refreshedAt != 0 && nanos - refreshedAt < REFRESH.toNanos()) {
                return;
            }
            refreshedAt = nanos;
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT paused_until, rate_factor, budget_rps FROM migration_source_throttle WHERE source_ref = ?",
                    sourceRef);
            if (rows.isEmpty()) {
                return;
            }
            Map<String, Object> row = rows.get(0);
            Object paused = row.get("paused_until");
            Instant shared = paused == null ? null : ((Timestamp) paused).toInstant();
            if (shared != null && (pausedUntil == null || shared.isAfter(pausedUntil))) {
                pausedUntil = shared;
            }
            factor = ((Number) row.get("rate_factor")).doubleValue();
            Object b = row.get("budget_rps");
            budget = b == null ? defaultBudget : ((Number) b).doubleValue();
        }

        /** 토큰 하나를 예약한다. 기다려야 할 시간을 돌려준다(0이면 즉시). */
        synchronized Duration reserve(Instant now, int nodes) {
            if (pausedUntil != null && pausedUntil.isAfter(now)) {
                return Duration.between(now, pausedUntil);
            }
            double rate = Math.max(0.01, budget * factor / Math.max(1, nodes));
            if (lastRefill == null) {
                lastRefill = now;
            }
            double elapsed = Math.max(0, Duration.between(lastRefill, now).toNanos() / 1e9);
            // 버스트는 1초 분량까지만 모아 둔다.
            tokens = Math.min(Math.max(1, rate), tokens + elapsed * rate);
            lastRefill = now;
            tokens -= 1;
            if (tokens >= 0) {
                return Duration.ZERO;
            }
            return Duration.ofNanos((long) (-tokens / rate * 1e9));
        }

        synchronized Duration pausedFor(Instant now) {
            return pausedUntil != null && pausedUntil.isAfter(now) ? Duration.between(now, pausedUntil) : Duration.ZERO;
        }

        synchronized void release() {
            tokens += 1;
        }

        synchronized double decrease(double multiplier, Instant until) {
            factor = Math.max(FACTOR_MIN, factor * multiplier);
            if (pausedUntil == null || until.isAfter(pausedUntil)) {
                pausedUntil = until;
            }
            backoffStep = Math.min(backoffStep + 1, 5);
            return factor;
        }

        /** Retry-After가 없을 때: 30초부터 두 배씩, 10분 상한. */
        synchronized Duration nextBackoff() {
            long seconds = Math.min(600, 30L << Math.min(backoffStep, 5));
            return Duration.ofSeconds(seconds);
        }

        /** @return 계수가 바뀌었으면 새 값 */
        synchronized Double observe(Instant now, Duration latency) {
            double ms = latency.toNanos() / 1e6;
            shortLatencyMs = shortLatencyMs < 0 ? ms : shortLatencyMs * 0.8 + ms * 0.2;
            longLatencyMs = longLatencyMs < 0 ? ms : longLatencyMs * 0.99 + ms * 0.01;
            backoffStep = 0;
            if (Duration.between(lastAdjust, now).compareTo(Duration.ofMinutes(1)) < 0) {
                return null;
            }
            double before = factor;
            if (longLatencyMs > 0 && shortLatencyMs > longLatencyMs * 2) {
                factor = Math.max(FACTOR_MIN, factor * 0.8);
            } else if (factor < 1.0) {
                factor = Math.min(1.0, factor + 0.05);
            }
            lastAdjust = now;
            return before == factor ? null : factor;
        }
    }
}
