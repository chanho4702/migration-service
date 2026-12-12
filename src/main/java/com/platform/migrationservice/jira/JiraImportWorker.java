package com.platform.migrationservice.jira;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Jira 이관 전용 스레드. 위키 이관 풀(META·BYTES·WRITE)과 나눈 이유는 원장이 다르고, 한쪽 대형 이관이 다른 쪽을 굶기지 않게
 * 하려는 것이다. 테스트에서는 같은 스위치로 꺼지고 테스트가 {@link JiraImportEngine#tick()}을 직접 부른다.
 */
@Component
@ConditionalOnProperty(name = "platform.migration.worker.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
class JiraImportWorker implements SmartLifecycle {

    private static final long IDLE_MILLIS = 2_000;

    private final JiraImportEngine engine;
    private final JiraAttachmentCopier attachments;
    private final JiraImportProperties properties;
    private final List<Thread> threads = new ArrayList<>();
    private ScheduledExecutorService timer;
    private volatile boolean running;

    @Override
    public void start() {
        running = true;
        timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("jira-import-timer").factory());
        long beat = properties.lease().toSeconds() / 3;
        timer.scheduleWithFixedDelay(() -> guard(engine::heartbeat), beat, beat, TimeUnit.SECONDS);
        timer.scheduleWithFixedDelay(() -> guard(attachments::closeStalled), 10, 10, TimeUnit.SECONDS);
        timer.scheduleWithFixedDelay(() -> guard(attachments::sweep), 1, 60, TimeUnit.MINUTES);
        for (int i = 0; i < properties.threads(); i++) {
            threads.add(Thread.ofPlatform().daemon().name("jira-import-" + i).start(this::loop));
        }
    }

    private void loop() {
        while (running) {
            boolean worked = false;
            try {
                worked = engine.tick();
            } catch (RuntimeException e) {
                log.error("Jira 이관 워커 루프 오류", e);
            }
            if (!worked) {
                try {
                    Thread.sleep(IDLE_MILLIS);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    private static void guard(Runnable task) {
        try {
            task.run();
        } catch (RuntimeException e) {
            log.warn("Jira 이관 정비 작업 실패", e);
        }
    }

    @Override
    public void stop() {
        running = false;
        threads.forEach(Thread::interrupt);
        threads.clear();
        timer.shutdownNow();
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
