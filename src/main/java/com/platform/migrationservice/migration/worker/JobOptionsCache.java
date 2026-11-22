package com.platform.migrationservice.migration.worker;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.platform.migrationservice.migration.model.MigrationJobOptions;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/** 잡 옵션 짧은 캐시(30초) — 항목마다 잡 행을 다시 읽지 않는다. */
@Component
@RequiredArgsConstructor
public class JobOptionsCache {

    private final JdbcTemplate jdbc;
    private final Cache<Long, MigrationJobOptions> cache = Caffeine.newBuilder()
            .maximumSize(10_000).expireAfterWrite(Duration.ofSeconds(30)).build();

    public MigrationJobOptions get(long jobId) {
        return cache.get(jobId, id -> {
            List<String> rows = jdbc.queryForList("SELECT options_json FROM migration_job WHERE id = ?", String.class, id);
            return MigrationJobOptions.parse(rows.isEmpty() ? null : rows.get(0));
        });
    }
}
