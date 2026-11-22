package com.platform.migrationservice.migration.worker;

import com.platform.migrationservice.migration.model.MigrationLane;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationStage;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 이관 미터(10_planner_spec §C-9, 감사 S-49). /actuator/prometheus로 Alloy가 긁는다. 태그에 잡 id를 넣지
 * 않는다 — 잡 단위 진행은 상태 API(집계 테이블)가 정본이고, 미터는 노드 단위 처리율·병목을 본다.
 */
@Component
public class MigrationMetrics {

    private final MeterRegistry registry;
    private final Timer claimLatency;
    private final Map<MigrationLane, AtomicInteger> inflight = new EnumMap<>(MigrationLane.class);
    private final AtomicLong stagingBytes = new AtomicLong();
    private final AtomicLong payloadBytes = new AtomicLong();

    public MigrationMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.claimLatency = Timer.builder("migration_claim_latency")
                .description("원장 배치 claim 지연")
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(registry);
        for (MigrationLane lane : MigrationLane.values()) {
            AtomicInteger gauge = new AtomicInteger();
            inflight.put(lane, gauge);
            Gauge.builder("migration_inflight", gauge, AtomicInteger::get)
                    .description("풀별 처리 중 항목 수").tag("pool", lane.name()).register(registry);
        }
        Gauge.builder("migration_staging_bytes", stagingBytes, AtomicLong::get)
                .description("스테이징 볼륨 사용량").baseUnit("bytes").register(registry);
        Gauge.builder("migration_payload_bytes", payloadBytes, AtomicLong::get)
                .description("페이로드 저장소 사용량").baseUnit("bytes").register(registry);
    }

    public void claimLatency(long nanos) {
        claimLatency.record(Duration.ofNanos(nanos));
    }

    public void stageOutcome(MigrationProvider provider, MigrationStage stage, String outcome) {
        Counter.builder("migration_items_total").description("단계 결과 수")
                .tag("kind", "PAGE").tag("provider", provider.name()).tag("stage", stage.name())
                .tag("outcome", outcome).register(registry).increment();
    }

    public void bytes(String direction, long count) {
        Counter.builder("migration_bytes_total").baseUnit("bytes").tag("direction", direction)
                .register(registry).increment(count);
    }

    public void throttled(String sourceRef, Duration waited) {
        Counter.builder("migration_throttle_seconds_total").description("원본 속도 제한으로 쉰 시간")
                .tag("source", sourceRef).register(registry).increment(waited.toMillis() / 1000.0);
    }

    public void wikiRequest(String op, long nanos) {
        Timer.builder("migration_wiki_request").tag("op", op).register(registry).record(Duration.ofNanos(nanos));
    }

    public AtomicInteger inflight(MigrationLane lane) {
        return inflight.get(lane);
    }

    public void stagingBytes(long value) {
        stagingBytes.set(value);
    }

    public void payloadBytes(long value) {
        payloadBytes.set(value);
    }
}
