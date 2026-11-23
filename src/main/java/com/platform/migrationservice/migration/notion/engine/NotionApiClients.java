package com.platform.migrationservice.migration.notion.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.migration.model.MigrationJobOptions;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.notion.api.NotionApiClient;
import com.platform.migrationservice.migration.notion.api.NotionApiSettings;
import com.platform.migrationservice.migration.notion.api.NotionFileDownloader;
import com.platform.migrationservice.migration.notion.api.NotionFileSourceResolver;
import com.platform.migrationservice.migration.notion.api.NotionRequestBudget;
import com.platform.migrationservice.migration.ratelimit.SourceRateLimiter;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 잡의 원본(토큰)·옵션(예산)으로 노션 API 클라이언트를 만든다.
 *
 * <p>예산은 엔진의 분산 제한기({@link SourceRateLimiter}, 노드 하트비트로 나눈 토큰 버킷 + 공유
 * {@code paused_until} + AIMD)를 그대로 쓴다. 클라이언트는 그 자리에서 기다리지 않는다
 * ({@code maxInPlaceRetries = 0}) — 429·5xx는 곧장 예외로 올라오고, {@link NotionIssues#fromApi}가 원장 의미
 * (THROTTLED·RETRYABLE)로 바꾼다. 스레드를 몇 분씩 재우지 않는다는 엔진 규칙(X-6)이다.</p>
 */
@Component
public class NotionApiClients {

    private final SourceRateLimiter limiter;
    private final ObjectMapper objectMapper;
    private final URI baseUrl;
    private final List<String> fileHosts;

    /** 노션 파일(서명 URL) 다운로드 예산 — API 예산과 따로(기획 §C-5: 20 rps). */
    public static final double FILE_BUDGET = 20.0;

    public NotionApiClients(SourceRateLimiter limiter, ObjectMapper objectMapper,
                            @Value("${platform.migration.notion.base-url:https://api.notion.com}") String baseUrl,
                            @Value("${platform.migration.notion.extra-file-hosts:}") List<String> extraFileHosts) {
        this.limiter = limiter;
        this.objectMapper = objectMapper;
        this.baseUrl = URI.create(baseUrl);
        List<String> hosts = new ArrayList<>(NotionApiSettings.DEFAULT_FILE_HOSTS);
        if (extraFileHosts != null) {
            extraFileHosts.stream().map(String::trim).filter(host -> !host.isEmpty()).forEach(hosts::add);
        }
        this.fileHosts = List.copyOf(hosts);
    }

    /** 파일 예산 키 — 같은 워크스페이스의 파일 다운로드가 함께 쓴다(X-6 권장 형식). */
    public static String fileSourceRef(String sourceInstanceId) {
        return "notion-file:" + sourceInstanceId;
    }

    /**
     * 위치 → 지금 유효한 URL로 받는 다운로더. URL은 열 때마다 블록·속성을 다시 조회해 얻는다(1시간 만료 —
     * 원장에는 위치만 있다). 호스트는 노션 S3 허용 목록만(SSRF 규칙의 유일한 예외).
     */
    public NotionFileDownloader fileDownloader(MigrationSource source, String sourceInstanceId, double apiBudget) {
        NotionApiClient client = client(source, sourceInstanceId, apiBudget);
        return new NotionFileDownloader(new NotionFileSourceResolver.Api(client),
                new LedgerBudget(limiter, fileSourceRef(sourceInstanceId), FILE_BUDGET), fileHosts,
                Duration.ofMinutes(10), Clock.systemUTC());
    }

    /** 원본 단위 예산 키 — 같은 워크스페이스를 보는 잡이 함께 쓴다(X-6 권장 형식). */
    public static String sourceRef(String sourceInstanceId) {
        return "notion:" + sourceInstanceId;
    }

    public SourceRateLimiter limiter() {
        return limiter;
    }

    /** 잡 옵션의 원본 예산(없으면 2.5, 상한 3). */
    public static double budget(String optionsJson) {
        Double configured = MigrationJobOptions.parse(optionsJson).sourceRateLimit();
        if (configured == null || configured <= 0) {
            return NotionApiSettings.DEFAULT_RPS;
        }
        return Math.min(configured, NotionApiSettings.MAX_RPS);
    }

    public NotionApiClient client(MigrationSource source, String sourceInstanceId, double budget) {
        if (source == null || source.getAuthToken() == null || source.getAuthToken().isBlank()) {
            throw MigrationStageException.permanent(NotionIssues.SOURCE_MISSING);
        }
        NotionApiSettings settings = new NotionApiSettings(baseUrl, source.getAuthToken(),
                NotionApiSettings.PINNED_VERSION, budget, 0, Duration.ofSeconds(60), Duration.ofSeconds(30),
                NotionApiSettings.DEFAULT_FILE_HOSTS);
        return new NotionApiClient(settings, new LedgerBudget(limiter, sourceRef(sourceInstanceId), budget),
                objectMapper, duration -> Thread.sleep(duration.toMillis()));
    }

    /** {@code {"rootPageIds":[…]}} — 잡 생성 때 검증한 값을 그대로 읽는다. */
    public List<String> rootPageIds(MigrationSource source) {
        List<String> roots = new ArrayList<>();
        if (source == null || source.getConfigJson() == null) {
            return roots;
        }
        try {
            JsonNode config = objectMapper.readTree(source.getConfigJson());
            config.path("rootPageIds").forEach(node -> roots.add(node.asText()));
        } catch (Exception exception) {
            throw MigrationStageException.permanent(NotionIssues.SOURCE_INVALID);
        }
        return roots;
    }

    /** 엔진 분산 제한기를 노션 클라이언트 예산 훅으로. 429 기록은 {@link NotionIssues#fromApi}가 한 번만 한다. */
    static final class LedgerBudget implements NotionRequestBudget {
        private final SourceRateLimiter limiter;
        private final String sourceRef;
        private final double budget;
        private final ThreadLocal<Long> startedAt = new ThreadLocal<>();

        LedgerBudget(SourceRateLimiter limiter, String sourceRef, double budget) {
            this.limiter = limiter;
            this.sourceRef = sourceRef;
            this.budget = budget;
        }

        @Override
        public void acquire() {
            limiter.acquire(sourceRef, budget, NotionIssues.THROTTLED);
            startedAt.set(System.nanoTime());
        }

        @Override
        public void onSuccess() {
            Long started = startedAt.get();
            Duration latency = started == null ? Duration.ZERO : Duration.ofNanos(System.nanoTime() - started);
            limiter.onSuccess(sourceRef, budget, latency);
        }
    }
}
