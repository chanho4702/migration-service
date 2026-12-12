package com.platform.migrationservice.jira;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Jira 이관 원장(V12). 점유는 SKIP LOCKED + 점유 토큰이고, 결과는 토큰이 아직 내 것일 때만 쓴다 —
 * 점유를 잃은 워커가 늦게 쓴 결과가 다른 노드의 결과를 덮지 않는다.
 */
@Repository
public class JiraImportStore {

    /** 훑기를 끝냈다는 표시. 다음 일(사람 찾기)이 실패해도 처음부터 다시 훑지 않는다. */
    static final String SCAN_DONE = "#done";

    record Job(long id, String name, String status, String phase, JiraKind kind, String baseUrl, String email,
               String token, String projectKey, String sourceProjectId, String sourceProjectName, Long sourceTotal,
               Long targetProjectId, String targetProjectKey, String targetProjectName, Options options,
               String scanCursor, String scanJql, Instant scanStartedAt, int runNo, String runMode, Instant runStartedAt,
               Long runBy, Instant syncedAt, String errorCode, int attempts, Instant readyAt, UUID leaseToken,
               long createdBy, Instant createdAt, Instant updatedAt, Instant finishedAt) {

        boolean active() {
            return status.equals("ANALYZING") || status.equals("RUNNING");
        }

        /** ALM이 "어느 원본에서 왔는가"를 아는 이름. */
        String source() {
            return prefix() + sourceProjectId;
        }

        String importKey(String kind, String id) {
            return prefix() + kind + ":" + id;
        }

        private String prefix() {
            return "jira:" + JiraCredentials.instance(baseUrl) + ":";
        }

        String issueUrl(String key) {
            return baseUrl + "/browse/" + key;
        }
    }

    record Options(boolean comments, boolean attachments, boolean worklogs, boolean watchers, boolean securedIssues,
                   boolean skipConflicts) {
    }

    record IssueRow(long id, long jobId, String sourceId, String sourceKey, long number, String title, String status,
                    int attempts, UUID claimToken, Long targetIssueId, String targetKey, String errorCode, Counts counts) {
    }

    /** 원본에 있다고 알려진 수(total)와 처리한 수. skipped는 공개 제한이라 일부러 안 옮긴 수다. */
    record Counts(int comments, int commentsDone, int commentsSkipped, int attachments, long attachmentBytes,
                  long attachmentMax, int attachmentsDone, int attachmentsFailed, int worklogs, int worklogsDone,
                  int worklogsSkipped) {
    }

    record Scanned(String sourceId, String key, long number, String title, String updated, int comments,
                   int attachments, long attachmentBytes, long attachmentMax, int worklogs) {
    }

    record Value(String kind, String sourceId, String name, String detail, String username, long uses, String target,
                 String decidedBy, String candidate, boolean lookedUp) {
    }

    record Relation(String kind, String sourceId, String fromKey, String toKey, String linkType, String outcome) {
    }

    record LogRow(long id, String severity, String code, String issueKey, String ref, String message, String sourceUrl,
                  Instant createdAt) {
    }

    record Totals(long issues, long pending, long done, long partial, long failed, long skipped, long comments,
                  long commentsDone, long commentsSkipped, long attachments, long attachmentBytes, long attachmentMax,
                  long attachmentsDone, long attachmentsFailed, long worklogs, long worklogsDone, long worklogsSkipped,
                  long minNumber, long maxNumber) {
    }

    private static final RowMapper<Job> JOB = (rs, n) -> new Job(rs.getLong("id"), rs.getString("name"),
            rs.getString("status"), rs.getString("phase"), JiraKind.valueOf(rs.getString("source_kind")),
            rs.getString("base_url"), rs.getString("email"), rs.getString("auth_token"), rs.getString("project_key"),
            rs.getString("source_project_id"), rs.getString("source_project_name"), number(rs, "source_total"),
            number(rs, "target_project_id"), rs.getString("target_project_key"), rs.getString("target_project_name"),
            new Options(rs.getBoolean("include_comments"), rs.getBoolean("include_attachments"),
                    rs.getBoolean("include_worklogs"), rs.getBoolean("include_watchers"),
                    rs.getBoolean("include_secured"), rs.getBoolean("skip_conflicts")),
            rs.getString("scan_cursor"), rs.getString("scan_jql"), instant(rs, "scan_started_at"), rs.getInt("run_no"),
            rs.getString("run_mode"), instant(rs, "run_started_at"), number(rs, "run_by"), instant(rs, "synced_at"),
            rs.getString("error_code"), rs.getInt("attempts"), instant(rs, "ready_at"),
            rs.getObject("lease_token", UUID.class), rs.getLong("created_by"), instant(rs, "created_at"),
            instant(rs, "updated_at"), instant(rs, "finished_at"));

    private static final RowMapper<IssueRow> ISSUE = (rs, n) -> new IssueRow(rs.getLong("id"), rs.getLong("job_id"),
            rs.getString("source_id"), rs.getString("source_key"), rs.getLong("number"), rs.getString("title"),
            rs.getString("status"), rs.getInt("attempts"), rs.getObject("claim_token", UUID.class),
            number(rs, "target_issue_id"), rs.getString("target_key"), rs.getString("error_code"),
            new Counts(rs.getInt("comments_total"), rs.getInt("comments_done"), rs.getInt("comments_skipped"),
                    rs.getInt("attachments_total"), rs.getLong("attachment_bytes"), rs.getLong("attachment_max"),
                    rs.getInt("attachments_done"), rs.getInt("attachments_failed"), rs.getInt("worklogs_total"),
                    rs.getInt("worklogs_done"), rs.getInt("worklogs_skipped")));

    private static final RowMapper<Value> VALUE = (rs, n) -> new Value(rs.getString("kind"), rs.getString("source_id"),
            rs.getString("name"), rs.getString("detail"), rs.getString("username"), rs.getLong("uses"),
            rs.getString("target"), rs.getString("decided_by"), rs.getString("candidate"), rs.getBoolean("looked_up"));

    private static final RowMapper<LogRow> LOG = (rs, n) -> new LogRow(rs.getLong("id"), rs.getString("severity"),
            rs.getString("code"), rs.getString("issue_key"), rs.getString("ref"), rs.getString("message"),
            rs.getString("source_url"), instant(rs, "created_at"));

    private static final RowMapper<Relation> RELATION = (rs, n) -> new Relation(rs.getString("kind"),
            rs.getString("source_id"), rs.getString("from_key"), rs.getString("to_key"), rs.getString("link_type"),
            rs.getString("outcome"));

    private final JdbcTemplate jdbc;

    public JiraImportStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // -- 작업 ---------------------------------------------------------

    long create(String name, JiraCredentials c, String encryptedToken, String projectKey, String projectId,
                String projectName, Options o, long userId) {
        Timestamp now = now();
        return jdbc.queryForObject("""
                INSERT INTO jira_import_job (name, status, phase, source_kind, base_url, email, auth_token, project_key,
                    source_project_id, source_project_name, include_comments, include_attachments, include_worklogs,
                    include_watchers, include_secured, ready_at, created_by, created_at, updated_at)
                VALUES (?, 'ANALYZING', 'ANALYZE', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, name, c.kind().name(), c.baseUrl(), c.email(), encryptedToken, projectKey, projectId,
                projectName, o.comments(), o.attachments(), o.worklogs(), o.watchers(), o.securedIssues(), now, userId,
                now, now);
    }

    Optional<Job> job(long id) {
        return jdbc.query("SELECT * FROM jira_import_job WHERE id = ?", JOB, id).stream().findFirst();
    }

    List<Job> jobs() {
        return jdbc.query("SELECT * FROM jira_import_job ORDER BY id DESC LIMIT 200", JOB);
    }

    boolean delete(long id) {
        return jdbc.update("DELETE FROM jira_import_job WHERE id = ? AND status NOT IN ('ANALYZING', 'RUNNING')", id) == 1;
    }

    void setTarget(long id, AlmImportClient.ProjectInfo target) {
        jdbc.update("UPDATE jira_import_job SET target_project_id = ?, target_project_key = ?, target_project_name = ?, "
                + "updated_at = now() WHERE id = ?", target.id(), target.key(), target.name(), id);
    }

    void setOptions(long id, Options o) {
        jdbc.update("UPDATE jira_import_job SET include_comments = ?, include_attachments = ?, include_worklogs = ?, "
                        + "include_watchers = ?, include_secured = ?, updated_at = now() WHERE id = ?",
                o.comments(), o.attachments(), o.worklogs(), o.watchers(), o.securedIssues(), id);
    }

    void setCredentials(long id, String email, String encryptedToken) {
        jdbc.update("UPDATE jira_import_job SET email = ?, auth_token = ?, updated_at = now() WHERE id = ?", email,
                encryptedToken, id);
    }

    List<Map<String, Object>> storedTokens() {
        return jdbc.queryForList("SELECT id, auth_token FROM jira_import_job WHERE auth_token IS NOT NULL");
    }

    void replaceToken(long id, String before, String after) {
        jdbc.update("UPDATE jira_import_job SET auth_token = ? WHERE id = ? AND auth_token = ?", after, id, before);
    }

    /** 처음 점검 또는 다시 점검. 이미 옮긴 적이 있으면 항목은 남긴다(대상 이슈 번호·결과가 거기 있다). */
    @Transactional
    public boolean startAnalysis(long id) {
        int changed = jdbc.update("""
                UPDATE jira_import_job SET status = 'ANALYZING', phase = 'ANALYZE', scan_cursor = NULL, scan_jql = NULL,
                       scan_started_at = NULL, error_code = NULL, attempts = 0, ready_at = now(), lease_token = NULL,
                       lease_until = NULL, updated_at = now()
                 WHERE id = ? AND run_no = 0 AND status IN ('READY', 'FAILED', 'CANCELLED')
                """, id);
        if (changed == 1) {
            jdbc.update("DELETE FROM jira_import_issue WHERE job_id = ?", id);
            jdbc.update("DELETE FROM jira_import_log WHERE job_id = ?", id);
            jdbc.update("UPDATE jira_import_value SET uses = 0, looked_up = FALSE WHERE job_id = ?", id);
        }
        return changed == 1;
    }

    /** 실행 시작. phase는 원본을 다시 훑을지(SCAN) 이미 아는 이슈부터 할지(ISSUES)다. */
    @Transactional
    public boolean startRun(long id, String mode, String phase, long userId, boolean skipConflicts) {
        int changed = jdbc.update("""
                UPDATE jira_import_job SET status = 'RUNNING', phase = ?, run_no = run_no + 1, run_mode = ?,
                       run_started_at = now(), run_by = ?, skip_conflicts = ?, scan_cursor = NULL, scan_jql = NULL,
                       scan_started_at = NULL, error_code = NULL, attempts = 0, ready_at = now(), lease_token = NULL,
                       lease_until = NULL, finished_at = NULL, updated_at = now()
                 WHERE id = ? AND synced_at IS NOT NULL
                   AND status IN ('READY', 'COMPLETED', 'COMPLETED_WITH_WARNINGS', 'FAILED', 'CANCELLED')
                """, phase, mode, userId, skipConflicts, id);
        if (changed == 1) {
            jdbc.update("""
                    UPDATE jira_import_issue SET status = 'PENDING', attempts = 0, ready_at = now(), claim_token = NULL,
                           lease_until = NULL, error_code = NULL, updated_at = now()
                     WHERE job_id = ? AND status <> 'PENDING' AND (? OR status IN ('RUNNING', 'PARTIAL', 'FAILED', 'SKIPPED'))
                    """, id, mode.equals("FULL"));
            // 한쪽 이슈가 없어 못 이은 것은 다시 본다
            jdbc.update("UPDATE jira_import_relation SET outcome = NULL WHERE job_id = ? AND outcome IN ('MISSING', 'SKIPPED')", id);
        }
        return changed == 1;
    }

    /** 진행 중인 워커의 점유를 함께 끊는다 — 늦게 끝난 단계가 상태를 되돌리지 못한다. */
    @Transactional
    public boolean stop(long id, String status, List<String> from, String errorCode, boolean purgeToken) {
        int changed = jdbc.update("UPDATE jira_import_job SET status = ?, error_code = ?, lease_token = NULL, "
                        + "lease_until = NULL, auth_token = CASE WHEN ? THEN NULL ELSE auth_token END, "
                        + "finished_at = CASE WHEN ? THEN now() ELSE finished_at END, updated_at = now() "
                        + "WHERE id = ? AND status = ANY(string_to_array(?, ','))",
                status, errorCode, purgeToken, purgeToken, id, String.join(",", from));
        if (changed == 1) {
            jdbc.update("UPDATE jira_import_issue SET status = 'PENDING', claim_token = NULL, lease_until = NULL, "
                    + "ready_at = now() WHERE job_id = ? AND status = 'RUNNING'", id);
        }
        return changed == 1;
    }

    boolean resume(long id) {
        return jdbc.update("UPDATE jira_import_job SET status = 'RUNNING', error_code = NULL, attempts = 0, "
                + "ready_at = now(), updated_at = now() WHERE id = ? AND status = 'PAUSED'", id) == 1;
    }

    // -- 작업 단계 점유 -------------------------------------------------

    Optional<Job> claimStep(Duration lease) {
        return jdbc.query("""
                UPDATE jira_import_job SET lease_token = ?, lease_until = now() + ? * interval '1 second'
                 WHERE id = (SELECT id FROM jira_import_job
                              WHERE (status = 'ANALYZING' OR status = 'RUNNING' AND phase <> 'ISSUES')
                                AND ready_at <= now() AND (lease_until IS NULL OR lease_until < now())
                              ORDER BY ready_at, id LIMIT 1 FOR UPDATE SKIP LOCKED)
                RETURNING *
                """, JOB, UUID.randomUUID(), lease.toSeconds()).stream().findFirst();
    }

    /** 점유가 아직 내 것인지 보고 작업 행을 잠근다. 같은 트랜잭션의 나머지 쓰기가 이 잠금 안에서 돈다. */
    boolean lockStep(Job job) {
        return !jdbc.queryForList("SELECT id FROM jira_import_job WHERE id = ? AND lease_token = ? FOR UPDATE",
                Long.class, job.id(), job.leaseToken()).isEmpty();
    }

    void startScan(Job job, String jql, Long total) {
        jdbc.update("UPDATE jira_import_job SET scan_jql = ?, scan_cursor = NULL, scan_started_at = now(), "
                        + "source_total = COALESCE(?, source_total) WHERE id = ? AND lease_token = ?",
                jql, total, job.id(), job.leaseToken());
    }

    @Transactional
    public void restartScan(Job job) {
        if (lockStep(job)) {
            if (job.phase().equals("ANALYZE")) {
                jdbc.update("UPDATE jira_import_value SET uses = 0 WHERE job_id = ?", job.id());
            }
            jdbc.update("UPDATE jira_import_job SET scan_jql = NULL, scan_cursor = NULL, lease_token = NULL, "
                    + "lease_until = NULL, ready_at = now() WHERE id = ?", job.id());
        }
    }

    /** 훑은 한 묶음과 다음 자리를 함께 적는다 — 끊겨도 같은 묶음을 두 번 세지 않는다. */
    @Transactional
    public boolean saveScan(Job job, List<Scanned> issues, List<Value> values, String next) {
        if (!lockStep(job)) {
            return false;
        }
        boolean analyzing = job.phase().equals("ANALYZE");
        for (Scanned i : issues) {
            jdbc.update("""
                    INSERT INTO jira_import_issue AS t (job_id, source_id, source_key, number, title, source_updated, status,
                        ready_at, comments_total, attachments_total, attachment_bytes, attachment_max, worklogs_total, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'PENDING', now(), ?, ?, ?, ?, ?, now())
                    ON CONFLICT (job_id, source_id) DO UPDATE
                       SET source_key = EXCLUDED.source_key, number = EXCLUDED.number, title = EXCLUDED.title,
                           comments_total = EXCLUDED.comments_total, attachments_total = EXCLUDED.attachments_total,
                           attachment_bytes = EXCLUDED.attachment_bytes, attachment_max = EXCLUDED.attachment_max,
                           worklogs_total = EXCLUDED.worklogs_total, updated_at = now(),
                           attempts = CASE WHEN t.source_updated IS DISTINCT FROM EXCLUDED.source_updated THEN 0 ELSE t.attempts END,
                           ready_at = CASE WHEN t.source_updated IS DISTINCT FROM EXCLUDED.source_updated THEN now() ELSE t.ready_at END,
                           status = CASE WHEN t.source_updated IS DISTINCT FROM EXCLUDED.source_updated THEN 'PENDING' ELSE t.status END,
                           source_updated = EXCLUDED.source_updated
                    """, job.id(), i.sourceId(), i.key(), i.number(), i.title(), i.updated(), i.comments(),
                    i.attachments(), i.attachmentBytes(), i.attachmentMax(), i.worklogs());
        }
        for (Value v : values) {
            addValue(job.id(), v, analyzing);
        }
        jdbc.update("UPDATE jira_import_job SET scan_cursor = ?, attempts = 0, updated_at = now() WHERE id = ?",
                next == null ? SCAN_DONE : next, job.id());
        return true;
    }

    /** 처음 보는 값만 넣는다. 짝지은 값은 건드리지 않는다. */
    void addValue(long jobId, Value v, boolean count) {
        jdbc.update("""
                INSERT INTO jira_import_value AS t (job_id, kind, source_id, name, detail, username, uses)
                VALUES (?, ?, ?, ?, ?, ?, 1)
                ON CONFLICT (job_id, kind, source_id) DO UPDATE
                   SET name = EXCLUDED.name, detail = COALESCE(EXCLUDED.detail, t.detail), uses = t.uses + ?
                """, jobId, v.kind(), cut(v.sourceId(), 255), cut(v.name(), 255), cut(v.detail(), 320),
                cut(v.username(), 255), count ? 1 : 0);
    }

    /** 이 단계를 놓는다. ready가 있으면 그때까지 쉰다. */
    void releaseStep(Job job, Duration wait, String errorCode, boolean countAttempt) {
        jdbc.update("UPDATE jira_import_job SET lease_token = NULL, lease_until = NULL, error_code = ?, "
                        + "attempts = attempts + ?, ready_at = now() + ? * interval '1 millisecond', updated_at = now() "
                        + "WHERE id = ? AND lease_token = ?",
                errorCode, countAttempt ? 1 : 0, wait.toMillis(), job.id(), job.leaseToken());
    }

    /** 다음 단계로. synced면 이번 훑기의 시작 시각을 변경분 기준으로 남긴다. */
    boolean advance(Job job, String status, String phase, boolean synced) {
        return jdbc.update("""
                UPDATE jira_import_job SET status = ?, phase = ?, lease_token = NULL, lease_until = NULL, error_code = NULL,
                       attempts = 0, ready_at = now(), updated_at = now(),
                       synced_at = CASE WHEN ? THEN scan_started_at ELSE synced_at END
                 WHERE id = ? AND lease_token = ?
                """, status, phase, synced, job.id(), job.leaseToken()) == 1;
    }

    boolean finish(Job job, String status, String targetStats) {
        return jdbc.update("""
                UPDATE jira_import_job SET status = ?, phase = 'DONE', target_stats = ?, auth_token = NULL,
                       lease_token = NULL, lease_until = NULL, error_code = NULL, finished_at = now(), updated_at = now()
                 WHERE id = ? AND lease_token = ?
                """, status, targetStats, job.id(), job.leaseToken()) == 1;
    }

    String targetStats(long jobId) {
        return jdbc.queryForObject("SELECT target_stats FROM jira_import_job WHERE id = ?", String.class, jobId);
    }

    /** 남은 이슈가 없는 작업을 관계 잇기로 넘긴다. */
    int closeIssuePhase() {
        return jdbc.update("""
                UPDATE jira_import_job j SET phase = 'RELATIONS', attempts = 0, ready_at = now(), updated_at = now()
                 WHERE j.status = 'RUNNING' AND j.phase = 'ISSUES'
                   AND NOT EXISTS (SELECT 1 FROM jira_import_issue i
                                    WHERE i.job_id = j.id AND i.status IN ('PENDING', 'RUNNING'))
                """);
    }

    // -- 이슈 점유 ------------------------------------------------------

    Optional<IssueRow> claimIssue(Duration lease) {
        return jdbc.query("""
                UPDATE jira_import_issue SET status = 'RUNNING', claim_token = ?, lease_until = now() + ? * interval '1 second'
                 WHERE id = (SELECT i.id FROM jira_import_issue i JOIN jira_import_job j ON j.id = i.job_id
                              WHERE j.status = 'RUNNING' AND j.phase = 'ISSUES' AND j.ready_at <= now()
                                AND (i.status = 'PENDING' AND i.ready_at <= now()
                                     OR i.status = 'RUNNING' AND i.lease_until < now())
                              ORDER BY i.job_id, i.number LIMIT 1 FOR UPDATE OF i SKIP LOCKED)
                RETURNING *
                """, ISSUE, UUID.randomUUID(), lease.toSeconds()).stream().findFirst();
    }

    boolean holds(IssueRow row) {
        return !jdbc.queryForList("SELECT id FROM jira_import_issue WHERE id = ? AND claim_token = ?", Long.class,
                row.id(), row.claimToken()).isEmpty();
    }

    /** 하트비트 — 작업 단계와 이슈 점유를 함께 늘린다. */
    void extend(UUID token, Duration lease) {
        jdbc.update("UPDATE jira_import_issue SET lease_until = now() + ? * interval '1 second' WHERE claim_token = ?",
                lease.toSeconds(), token);
        jdbc.update("UPDATE jira_import_job SET lease_until = now() + ? * interval '1 second' WHERE lease_token = ?",
                lease.toSeconds(), token);
    }

    boolean finishIssue(IssueRow row, String status, String errorCode, Long targetId, String targetKey, Counts c) {
        return jdbc.update("""
                UPDATE jira_import_issue SET status = ?, error_code = ?, target_issue_id = COALESCE(?, target_issue_id),
                       target_key = COALESCE(?, target_key), comments_total = ?, comments_done = ?, comments_skipped = ?,
                       attachments_total = ?, attachment_bytes = ?, attachment_max = ?, attachments_done = ?,
                       attachments_failed = ?, worklogs_total = ?, worklogs_done = ?, worklogs_skipped = ?,
                       claim_token = NULL, lease_until = NULL, updated_at = now()
                 WHERE id = ? AND claim_token = ?
                """, status, errorCode, targetId, targetKey, c.comments(), c.commentsDone(), c.commentsSkipped(),
                c.attachments(), c.attachmentBytes(), c.attachmentMax(), c.attachmentsDone(), c.attachmentsFailed(),
                c.worklogs(), c.worklogsDone(), c.worklogsSkipped(), row.id(), row.claimToken()) == 1;
    }

    /** 다시 하려고 되돌려 놓는다. pauseJob이면 같은 작업의 다른 이슈도 그때까지 집지 않는다. */
    @Transactional
    public void retryIssue(IssueRow row, Duration wait, String errorCode, boolean countAttempt, boolean pauseJob) {
        int changed = jdbc.update("UPDATE jira_import_issue SET status = 'PENDING', claim_token = NULL, lease_until = NULL, "
                        + "attempts = attempts + ?, error_code = ?, ready_at = now() + ? * interval '1 millisecond', "
                        + "updated_at = now() WHERE id = ? AND claim_token = ?",
                countAttempt ? 1 : 0, errorCode, wait.toMillis(), row.id(), row.claimToken());
        if (changed == 1 && pauseJob) {
            jdbc.update("UPDATE jira_import_job SET ready_at = GREATEST(ready_at, now() + ? * interval '1 millisecond'), "
                    + "error_code = ? WHERE id = ? AND status = 'RUNNING'", wait.toMillis(), errorCode, row.jobId());
        }
    }

    void clearJobError(long jobId) {
        jdbc.update("UPDATE jira_import_job SET error_code = NULL WHERE id = ? AND status = 'RUNNING' AND error_code IS NOT NULL", jobId);
    }

    List<IssueRow> issues(long jobId, String status, int page, int size) {
        return jdbc.query("SELECT * FROM jira_import_issue WHERE job_id = ? AND (?::text IS NULL OR status = ?) "
                + "ORDER BY number LIMIT ? OFFSET ?", ISSUE, jobId, status, status, size, (long) page * size);
    }

    long countIssues(long jobId, String status) {
        return jdbc.queryForObject("SELECT count(*) FROM jira_import_issue WHERE job_id = ? "
                + "AND (?::text IS NULL OR status = ?)", Long.class, jobId, status, status);
    }

    /** 번호 순으로 끊어 읽는다(키 충돌 확인). */
    List<IssueRow> issuesAfter(long jobId, long number, int size) {
        return jdbc.query("SELECT * FROM jira_import_issue WHERE job_id = ? AND number > ? ORDER BY number LIMIT ?",
                ISSUE, jobId, number, size);
    }

    /** 원본 키 → 원본 id. 관계를 이을 때 import 키를 만들려고 쓴다. */
    Map<String, String> sourceIds(long jobId, List<String> keys) {
        Map<String, String> found = new java.util.HashMap<>();
        jdbc.query("SELECT source_key, source_id FROM jira_import_issue WHERE job_id = ? AND source_key = ANY(?)",
                ps -> {
                    ps.setLong(1, jobId);
                    ps.setArray(2, ps.getConnection().createArrayOf("varchar", keys.toArray()));
                }, rs -> {
                    found.put(rs.getString(1), rs.getString(2));
                });
        return found;
    }

    Totals totals(long jobId) {
        return jdbc.queryForObject("""
                SELECT count(*), count(*) FILTER (WHERE status IN ('PENDING', 'RUNNING')),
                       count(*) FILTER (WHERE status = 'DONE'), count(*) FILTER (WHERE status = 'PARTIAL'),
                       count(*) FILTER (WHERE status = 'FAILED'), count(*) FILTER (WHERE status = 'SKIPPED'),
                       COALESCE(sum(comments_total), 0), COALESCE(sum(comments_done), 0), COALESCE(sum(comments_skipped), 0),
                       COALESCE(sum(attachments_total), 0), COALESCE(sum(attachment_bytes), 0)::bigint,
                       COALESCE(max(attachment_max), 0), COALESCE(sum(attachments_done), 0),
                       COALESCE(sum(attachments_failed), 0), COALESCE(sum(worklogs_total), 0),
                       COALESCE(sum(worklogs_done), 0), COALESCE(sum(worklogs_skipped), 0),
                       COALESCE(min(number), 0), COALESCE(max(number), 0)
                  FROM jira_import_issue WHERE job_id = ?
                """, (rs, n) -> new Totals(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5),
                rs.getLong(6), rs.getLong(7), rs.getLong(8), rs.getLong(9), rs.getLong(10), rs.getLong(11),
                rs.getLong(12), rs.getLong(13), rs.getLong(14), rs.getLong(15), rs.getLong(16), rs.getLong(17),
                rs.getLong(18), rs.getLong(19)), jobId);
    }

    long attachmentsOver(long jobId, long bytes) {
        return jdbc.queryForObject("SELECT count(*) FROM jira_import_issue WHERE job_id = ? AND attachment_max > ?",
                Long.class, jobId, bytes);
    }

    /** 이관 상한을 넘는 파일은 올리지 않으니 저장소 여유를 볼 때 뺀다(이슈마다 가장 큰 파일만 안다). */
    long attachmentBytesWithin(long jobId, long limit) {
        return jdbc.queryForObject("SELECT COALESCE(sum(attachment_bytes - CASE WHEN attachment_max > ? THEN attachment_max "
                + "ELSE 0 END), 0)::bigint FROM jira_import_issue WHERE job_id = ?", Long.class, limit, jobId);
    }

    // -- 짝짓기 ---------------------------------------------------------

    List<Value> values(long jobId) {
        return jdbc.query("SELECT * FROM jira_import_value WHERE job_id = ? ORDER BY kind, uses DESC, name", VALUE, jobId);
    }

    Optional<Value> value(long jobId, String kind, String sourceId) {
        return jdbc.query("SELECT * FROM jira_import_value WHERE job_id = ? AND kind = ? AND source_id = ?", VALUE,
                jobId, kind, sourceId).stream().findFirst();
    }

    List<Value> usersToLookUp(long jobId, int limit) {
        return jdbc.query("SELECT * FROM jira_import_value WHERE job_id = ? AND kind = 'USER' AND NOT looked_up "
                + "ORDER BY source_id LIMIT ?", VALUE, jobId, limit);
    }

    /** 이메일로 찾은 사람(auto)은 바로 짝짓고, 이름으로 찾은 사람은 후보로만 둔다. 관리자가 정한 값은 덮지 않는다. */
    void lookedUp(long jobId, String sourceId, Long matched, Long candidate) {
        jdbc.update("""
                UPDATE jira_import_value SET looked_up = TRUE, candidate = ?,
                       target = CASE WHEN decided_by = 'ADMIN' THEN target ELSE ? END,
                       decided_by = CASE WHEN decided_by = 'ADMIN' THEN decided_by WHEN ?::text IS NULL THEN NULL ELSE 'AUTO' END
                 WHERE job_id = ? AND kind = 'USER' AND source_id = ?
                """, text(candidate), text(matched), text(matched), jobId, sourceId);
    }

    boolean decide(long jobId, String kind, String sourceId, String target, String by) {
        return jdbc.update("UPDATE jira_import_value SET target = ?, decided_by = ? WHERE job_id = ? AND kind = ? "
                        + "AND source_id = ? AND (? = 'ADMIN' OR decided_by IS DISTINCT FROM 'ADMIN')",
                target, target == null && !by.equals("ADMIN") ? null : by, jobId, kind, sourceId, by) == 1;
    }

    // -- 관계 -----------------------------------------------------------

    void addRelation(long jobId, Relation r) {
        jdbc.update("""
                INSERT INTO jira_import_relation (job_id, kind, source_id, from_key, to_key, link_type) VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (job_id, kind, source_id) DO UPDATE
                   SET from_key = EXCLUDED.from_key, to_key = EXCLUDED.to_key, link_type = EXCLUDED.link_type, outcome = NULL
                """, jobId, r.kind(), r.sourceId(), r.fromKey(), r.toKey(), r.linkType());
    }

    List<Relation> openRelations(long jobId, int limit) {
        return jdbc.query("SELECT * FROM jira_import_relation WHERE job_id = ? AND outcome IS NULL "
                + "ORDER BY kind DESC, source_id LIMIT ?", RELATION, jobId, limit);
    }

    void closeRelation(long jobId, Relation r, String outcome) {
        jdbc.update("UPDATE jira_import_relation SET outcome = ? WHERE job_id = ? AND kind = ? AND source_id = ?",
                outcome, jobId, r.kind(), r.sourceId());
    }

    // -- 기록 -----------------------------------------------------------

    void log(long jobId, String severity, String code, String issueKey, String ref, String message, String url) {
        jdbc.update("""
                INSERT INTO jira_import_log (job_id, severity, code, issue_key, ref, message, source_url, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, now())
                ON CONFLICT (job_id, code, issue_key, ref) DO UPDATE
                   SET severity = EXCLUDED.severity, message = EXCLUDED.message, source_url = EXCLUDED.source_url
                """, jobId, severity, code, issueKey, cut(ref, 255), cut(message, 1000), cut(url, 1000));
    }

    /** 이슈를 다시 처리하기 전에 지난 기록을 지운다 — 해결된 문제가 남아 있지 않게. 관계 기록은 관계 단계가 관리한다. */
    void clearIssueLog(long jobId, String issueKey) {
        jdbc.update("DELETE FROM jira_import_log WHERE job_id = ? AND issue_key = ? AND code NOT LIKE 'RELATION%'",
                jobId, issueKey);
    }

    void clearRelationLog(long jobId, String issueKey, String ref) {
        jdbc.update("DELETE FROM jira_import_log WHERE job_id = ? AND issue_key = ? AND ref = ? AND code LIKE 'RELATION%'",
                jobId, issueKey, ref);
    }

    void clearLog(long jobId, String codePrefix) {
        jdbc.update("DELETE FROM jira_import_log WHERE job_id = ? AND code LIKE ?", jobId, codePrefix + "%");
    }

    List<LogRow> log(long jobId, String severity, long afterId, int limit) {
        return jdbc.query("SELECT * FROM jira_import_log WHERE job_id = ? AND (?::text IS NULL OR severity = ?) AND id > ? "
                + "ORDER BY id LIMIT ?", LOG, jobId, severity, severity, afterId, limit);
    }

    Map<String, Long> logCounts(long jobId) {
        Map<String, Long> counts = new java.util.LinkedHashMap<>(Map.of("ERROR", 0L, "WARN", 0L, "INFO", 0L));
        jdbc.query("SELECT severity, count(*) FROM jira_import_log WHERE job_id = ? GROUP BY severity",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> counts.put(rs.getString(1), rs.getLong(2)), jobId);
        return counts;
    }

    private static Timestamp now() {
        return Timestamp.from(Instant.now());
    }

    private static Long number(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static String text(Long value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String cut(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
