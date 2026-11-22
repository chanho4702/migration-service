package com.platform.migrationservice.migration.worker;

import com.platform.migrationservice.migration.model.MigrationItem;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * 부모 대기(감사 S-29). 병렬 풀에서는 자식이 부모보다 먼저 RESOLVE에 닿을 수 있다. 부모가 **같은 잡에서 아직
 * 처리 중**이면 자식을 루트로 떨어뜨리지 않고 DEFERRED로 미룬다(시도 횟수 소모 없음, 30초~10분 간격).
 * 부모가 데드레터·건너뜀이거나 잡에 없거나, 최대 대기(기본 24시간)를 넘기면 기다리지 않는다 — 그때는
 * handler가 예전처럼 루트에 두고 PARENT_NOT_FOUND를 남긴다.
 */
@Component
@RequiredArgsConstructor
public class MigrationParentWait {

    public static final String PARENT_PENDING = "PARENT_PENDING";

    private final JdbcTemplate jdbc;
    private final MigrationWorkerProperties properties;

    /** 기다려야 하면 DEFERRED 예외를 던진다. */
    public void awaitParent(MigrationStageWork work, String parentExternalId) {
        if (parentExternalId == null || parentExternalId.isBlank()) {
            return;
        }
        if (work.deferredSince() != null
                && Duration.between(work.deferredSince(), work.now()).compareTo(properties.maxParentWait()) >= 0) {
            return;
        }
        List<String> status = jdbc.queryForList(
                "SELECT status FROM migration_item WHERE job_id = ? AND source_key = ?", String.class,
                work.jobId(), MigrationItem.sourceKeyFor(parentExternalId));
        if (status.isEmpty()) {
            return;
        }
        String parent = status.get(0);
        if (parent.equals("PENDING") || parent.equals("RUNNING") || parent.equals("RETRY_WAIT")
                || parent.equals("DEFERRED")) {
            throw MigrationStageException.deferred(PARENT_PENDING, null);
        }
    }
}
