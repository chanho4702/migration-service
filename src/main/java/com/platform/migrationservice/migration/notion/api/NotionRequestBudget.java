package com.platform.migrationservice.migration.notion.api;

import java.time.Duration;

/**
 * 원본 요청 예산 훅. 요청을 보내기 직전에 {@link #acquire()}, 429/529를 받으면 {@link #onThrottled}.
 *
 * <p>기본 구현({@link LocalTokenBucket})은 이 JVM 안의 토큰 버킷이다. 노드가 여럿이면 BE1의 분산
 * 제한기(기획 §C-5: 노드 하트비트로 예산 ÷ N, {@code migration_source_throttle.paused_until} 공유,
 * AIMD)가 이 인터페이스를 구현해 끼운다 — 클라이언트는 어느 쪽인지 모른다.</p>
 */
public interface NotionRequestBudget {

    /** 요청 하나를 보낼 자격을 얻을 때까지 막는다. */
    void acquire() throws InterruptedException;

    /** 원본이 멈추라고 했다. 분산 구현은 이 값을 공유 테이블에 기록해 다른 노드도 멈추게 한다. */
    default void onThrottled(Duration retryAfter) {
    }

    /** 성공 응답 — AIMD 구현이 속도를 다시 올리는 신호. */
    default void onSuccess() {
    }

    /**
     * 단일 JVM 토큰 버킷. 버스트 1 — 노션 제한이 "분당 평균"이라 몰아서 보내면 창 끝에서 429가 난다.
     * {@link #onThrottled}를 받으면 그 시간 동안 아무도 보내지 않는다.
     */
    final class LocalTokenBucket implements NotionRequestBudget {
        private final long intervalNanos;
        private final Clock clock;
        private long nextAllowed;

        public LocalTokenBucket(double requestsPerSecond) {
            this(requestsPerSecond, Clock.SYSTEM);
        }

        public LocalTokenBucket(double requestsPerSecond, Clock clock) {
            if (requestsPerSecond <= 0) {
                throw new IllegalArgumentException("rate must be positive");
            }
            this.intervalNanos = (long) (1_000_000_000L / requestsPerSecond);
            this.clock = clock;
            this.nextAllowed = clock.nanoTime();
        }

        @Override
        public void acquire() throws InterruptedException {
            long wait;
            synchronized (this) {
                long now = clock.nanoTime();
                long slot = Math.max(now, nextAllowed);
                nextAllowed = slot + intervalNanos;
                wait = slot - now;
            }
            if (wait > 0) {
                clock.sleepNanos(wait);
            }
        }

        @Override
        public synchronized void onThrottled(Duration retryAfter) {
            long until = clock.nanoTime() + retryAfter.toNanos();
            nextAllowed = Math.max(nextAllowed, until);
        }
    }

    /** 테스트가 시간을 갈아 끼울 수 있게. */
    interface Clock {
        Clock SYSTEM = new Clock() {
            @Override
            public long nanoTime() {
                return System.nanoTime();
            }

            @Override
            public void sleepNanos(long nanos) throws InterruptedException {
                Thread.sleep(nanos / 1_000_000L, (int) (nanos % 1_000_000L));
            }
        };

        long nanoTime();

        void sleepNanos(long nanos) throws InterruptedException;
    }
}
