package com.platform.migrationservice.migration.ledger;

import com.platform.migrationservice.migration.model.MigrationIssue;
import com.platform.migrationservice.migration.model.MigrationIssueSeverity;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 이슈를 원장에 남긴다(감사 S-16). 상세 행은 (잡, 심각도, 코드)마다 표본 상한(기본 1,000)까지만 쓰고,
 * 그 뒤는 집계 행의 overflow만 올린다 — 페이지마다 같은 경고가 나는 300만 페이지 잡이 이슈 행
 * 수천만을 만들지 않게. rows·occurrences 집계는 migration_issue 트리거가 맞춘다(V3).
 *
 * <p>같은 (항목, 이슈 키)는 행을 늘리지 않고 발생 수만 올린다(upsert). 호출자의 트랜잭션 안에서 돈다.
 */
@Component
@RequiredArgsConstructor
public class MigrationIssueRecorder {

    private final JdbcTemplate jdbc;

    @Value("${platform.migration.issue-sample-limit:1000}")
    private long sampleLimit = 1000;

    public void record(long jobId, Long itemId, MigrationIssueSeverity severity, String code, String sourcePath) {
        String issueKey = MigrationIssue.issueKeyFor(code, sourcePath);
        Long sampled = jdbc.queryForObject("""
                SELECT COALESCE(sum(rows), 0) FROM migration_issue_counter
                 WHERE job_id = ? AND severity = ? AND code = ?
                """, Long.class, jobId, severity.name(), code);
        if (sampled != null && sampled >= sampleLimit) {
            int bumped = itemId == null
                    ? jdbc.update("""
                        UPDATE migration_issue SET occurrence_count = occurrence_count + 1, updated_at = now(),
                               lock_version = lock_version + 1
                         WHERE job_id = ? AND item_id IS NULL AND issue_key = ?""", jobId, issueKey)
                    : jdbc.update("""
                        UPDATE migration_issue SET occurrence_count = occurrence_count + 1, updated_at = now(),
                               lock_version = lock_version + 1
                         WHERE job_id = ? AND item_id = ? AND issue_key = ?""", jobId, itemId, issueKey);
            if (bumped == 0) {
                jdbc.update("""
                        INSERT INTO migration_issue_counter AS c (job_id, severity, code, overflow) VALUES (?, ?, ?, 1)
                        ON CONFLICT (job_id, severity, code) DO UPDATE SET overflow = c.overflow + 1
                        """, jobId, severity.name(), code);
            }
            return;
        }
        if (itemId == null) {
            jdbc.update("""
                    INSERT INTO migration_issue (job_id, item_id, issue_key, severity, code, source_path)
                    VALUES (?, NULL, ?, ?, ?, ?)
                    ON CONFLICT (job_id, issue_key) WHERE item_id IS NULL
                    DO UPDATE SET occurrence_count = migration_issue.occurrence_count + 1, updated_at = now(),
                                  lock_version = migration_issue.lock_version + 1
                    """, jobId, issueKey, severity.name(), code, truncate(sourcePath));
        } else {
            jdbc.update("""
                    INSERT INTO migration_issue (job_id, item_id, issue_key, severity, code, source_path)
                    VALUES (?, ?, ?, ?, ?, ?)
                    ON CONFLICT (job_id, item_id, issue_key)
                    DO UPDATE SET occurrence_count = migration_issue.occurrence_count + 1, updated_at = now(),
                                  lock_version = migration_issue.lock_version + 1
                    """, jobId, itemId, issueKey, severity.name(), code, truncate(sourcePath));
        }
    }

    private static String truncate(String path) {
        return path.length() <= 1024 ? path : path.substring(0, 1024);
    }
}
