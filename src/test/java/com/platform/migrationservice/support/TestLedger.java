package com.platform.migrationservice.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

/**
 * 테스트 사이 원장 정리. 컨테이너 하나를 JVM 전체가 공유하므로(Testcontainers JDBC URL) 테스트마다 비운다.
 * 잡 파티션도 함께 버린다 — 남겨 두면 수백 개 쌓여 id 조회(전 파티션 탐색)가 느려진다.
 */
public final class TestLedger {

    private TestLedger() {
    }

    public static void reset(JdbcTemplate jdbc) {
        List<Long> jobIds = jdbc.queryForList("SELECT id FROM migration_job", Long.class);
        jdbc.execute("TRUNCATE migration_job, migration_object_map, migration_node, migration_source_throttle, "
                + "migration_payload_usage "
                + "CASCADE");
        for (Long jobId : jobIds) {
            jdbc.queryForObject("SELECT migration_drop_job_partitions(?)::text", String.class, jobId);
        }
    }
}
