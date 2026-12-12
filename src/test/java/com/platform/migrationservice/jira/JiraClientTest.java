package com.platform.migrationservice.jira;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.migration.ratelimit.SourceRateLimiter;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class JiraClientTest {

    /** 머리말만 주고 멎거나 한 글자씩 흘리는 원본이 워커나 화면 요청을 영원히 붙들지 않는다. */
    @Test
    void 본문이_멎거나_한없이_느리면_제한_시간에_그만둔다() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory()));
        server.createContext("/", e -> {
            e.sendResponseHeaders(200, 0);
            e.getResponseBody().write("{\"a\":\"".getBytes());
            e.getResponseBody().flush();
            try {
                for (int i = 0; i < 100; i++) {
                    Thread.sleep(200);
                    if (e.getRequestURI().getPath().contains("/api/2/")) {
                        e.getResponseBody().write('x');
                        e.getResponseBody().flush();
                    }
                }
            } catch (InterruptedException ignored) {
                // 서버를 닫는 중
            }
        });
        server.start();
        try {
            JiraImportProperties properties = new JiraImportProperties(Duration.ofSeconds(2), Duration.ofSeconds(1), 100, 50, 0,
                    8, Duration.ofMinutes(2), false, URI.create("http://localhost"), "", Duration.ofSeconds(1), Duration.ofSeconds(1));
            JiraClient client = new JiraClient(new ObjectMapper(), properties, Mockito.mock(SourceRateLimiter.class));
            for (JiraKind kind : JiraKind.values()) {
                JiraCredentials credentials = new JiraCredentials(kind, "http://127.0.0.1:" + server.getAddress().getPort(), "a@b.c", "t");
                MigrationStageException e = assertTimeoutPreemptively(Duration.ofSeconds(8),
                        () -> assertThrows(MigrationStageException.class, () -> client.myself(credentials)));
                assertThat(e.getCode()).isEqualTo(JiraCodes.UNAVAILABLE);
                assertThat(e.isRetryable()).isTrue();
            }
        } finally {
            server.stop(0);
        }
    }
}
