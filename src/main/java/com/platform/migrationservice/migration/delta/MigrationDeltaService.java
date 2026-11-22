package com.platform.migrationservice.migration.delta;

import com.platform.common.error.ConflictException;
import com.platform.common.error.ServiceUnavailableException;
import com.platform.migrationservice.migration.ImportKeys;
import com.platform.migrationservice.migration.MigrationJobService;
import com.platform.migrationservice.migration.discovery.DeltaScanListener;
import com.platform.migrationservice.migration.discovery.MigrationDiscoveryRunner;
import com.platform.migrationservice.migration.discovery.MigrationDiscoverySourceRegistry;
import com.platform.migrationservice.migration.ledger.MigrationIssueRecorder;
import com.platform.migrationservice.migration.model.MigrationIssueSeverity;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationJobOptions;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.wiki.WikiImportApi;
import com.platform.migrationservice.wiki.WikiImportCodes;
import com.platform.migrationservice.wiki.WikiPageExistence;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 증분 델타(W6, 10_planner_spec §C-6 · D-07 · E-2.13).
 *
 * <ul>
 *   <li><b>실행</b>: 잡 하나에 FULL 1회 + DELTA 여러 번({@code migration_run}). DELTA는 끝난 잡을 다시 열고(RUNNING)
 *       원본 목록을 처음부터 훑는다. 변경 판정은 발견 시점이다 — 상태 지문(버전 등)이 바뀐 문서만 처음 단계로
 *       되돌리고, 그대로인 문서는 원본 호출·위키 쓰기를 다시 하지 않는다(S-46). DC는 목록 API만으로 판정하므로
 *       델타의 원본 호출은 "목록 묶음 수 + 바뀐 문서 × 문서당 호출"이다.</li>
 *   <li><b>삭제 감지</b>: 목록 순회를 끝까지 마친 실행에서 못 본 문서는 missing_streak를 올린다. <b>연속 2회</b>
 *       못 봤을 때만 후보가 된다(권한 상실·색인 지연·토큰 범위를 삭제로 오판하지 않게). 기본은 보고만
 *       ({@code SOURCE_DELETED} 이슈 + 후보 목록). 잡 옵션 {@code propagateDeletes=TRASH}이고 관리자가 승인하면 위키
 *       휴지통으로 보낸다({@code expectedImportKey} 필수, 영구 삭제 없음). 후보가 문서의 2% 또는 1,000건을 넘으면
 *       {@code confirmLargeDelete} 없이 409.</li>
 *   <li><b>복원 존중(E-2.13)</b>: 휴지통으로 보낸 문서를 사람이 되살렸으면(위키에 다시 살아 있으면) 후보를
 *       RESTORED로 닫고 이후 델타가 다시 보내지 않는다. 원본에 다시 나타난 후보는 후보에서 빠진다.</li>
 * </ul>
 */
@Service
@Slf4j
public class MigrationDeltaService implements DeltaScanListener {

    public static final String SOURCE_DELETED = "SOURCE_DELETED";
    public static final String DELETE_REFUSED = "DELETE_PROPAGATION_REFUSED";
    static final int STREAK = 2;
    static final double GUARD_RATIO = 0.02;
    static final int GUARD_MAX = 1000;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final MigrationJobRepository jobs;
    private final MigrationSourceRepository sources;
    private final MigrationJobService jobService;
    private final MigrationDiscoveryRunner discovery;
    private final MigrationDiscoverySourceRegistry discoverySources;
    private final MigrationIssueRecorder issues;
    private final WikiImportApi wiki;
    private final WikiPageExistence existence;

    public MigrationDeltaService(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                                 MigrationJobRepository jobs, MigrationSourceRepository sources,
                                 MigrationJobService jobService,
                                 MigrationDiscoveryRunner discovery,
                                 MigrationDiscoverySourceRegistry discoverySources, MigrationIssueRecorder issues,
                                 WikiImportApi wiki, WikiPageExistence existence) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
        this.jobs = jobs;
        this.sources = sources;
        this.jobService = jobService;
        this.discovery = discovery;
        this.discoverySources = discoverySources;
        this.issues = issues;
        this.wiki = wiki;
        this.existence = existence;
    }

    public record Run(long id, String type, String status, Instant startedAt, Instant completedAt, long discovered,
                      long changed, long deletedCandidates) {
    }

    public record Candidate(long id, String externalObjectId, String title, Long targetPageId, String status,
                            Instant detectedAt) {
    }

    public record CandidatePage(List<Candidate> items, long total, Long nextAfter, boolean guardExceeded,
                                long guardThreshold) {
    }

    public record Approval(long approved, long trashed, long rejected) {
    }

    // -- 실행 ---------------------------------------------------------------

    /** DELTA 실행 — 끝난 잡을 다시 열고 비동기 발견을 시작한다. */
    public Run startDelta(long userId, long jobId, Instant now, boolean synchronous) {
        MigrationJob job = jobService.requireJobAccess(userId, jobId);
        if (job.getMode() != MigrationJobMode.IMPORT) {
            throw new ConflictException("시험 이관(DRY_RUN) 작업에는 델타를 돌릴 수 없습니다");
        }
        if (!job.getStatus().isTerminal() || job.getStatus() == MigrationJobStatus.CANCELLED) {
            throw new ConflictException("끝난 작업에만 델타를 돌릴 수 있습니다: " + job.getStatus());
        }
        if (discoverySources.find(job.getProvider()).isEmpty()) {
            throw new ConflictException("이 원본은 델타를 지원하지 않습니다: " + job.getProvider());
        }
        if (needsSecret(job.getProvider())
                && sources.findById(jobId).map(MigrationSource::getAuthToken).orElse(null) == null) {
            throw new ConflictException("원본 자격증명을 파기한 작업입니다 — 먼저 원본 자격증명을 다시 넣으세요");
        }
        Long runId = tx.execute(status -> {
            MigrationJob locked = jobs.findByIdForUpdate(jobId).orElseThrow();
            if (!locked.getStatus().isTerminal() || locked.getStatus() == MigrationJobStatus.CANCELLED) {
                throw new ConflictException("끝난 작업에만 델타를 돌릴 수 있습니다: " + locked.getStatus());
            }
            locked.reopen();
            jobs.saveAndFlush(locked);
            return insertRun(jobId, "DELTA", now);
        });
        if (synchronous) {
            discovery.runDeltaNow(jobId, runId, now);
        } else {
            discovery.requestDelta(jobId, runId, now);
        }
        return runs(userId, jobId).stream().filter(r -> r.id() == runId).findFirst().orElseThrow();
    }

    public List<Run> runs(long userId, long jobId) {
        jobService.requireJobAccess(userId, jobId);
        return jdbc.query("SELECT * FROM migration_run WHERE job_id = ? ORDER BY id DESC LIMIT 200",
                (rs, n) -> new Run(rs.getLong("id"), rs.getString("type"), rs.getString("status"),
                        instant(rs.getTimestamp("started_at")), instant(rs.getTimestamp("completed_at")),
                        rs.getLong("discovered"), rs.getLong("changed"), rs.getLong("deleted_candidates")), jobId);
    }

    private long insertRun(long jobId, String type, Instant now) {
        Long id = jdbc.queryForObject("""
                INSERT INTO migration_run (job_id, type, status, started_at) VALUES (?, ?, 'RUNNING', ?) RETURNING id
                """, Long.class, jobId, type, Timestamp.from(now));
        return id == null ? 0 : id;
    }

    // -- 삭제 감지 -------------------------------------------------------------

    @Override
    public void scanned(long jobId, long runId, Instant now, long touched) {
        tx.executeWithoutResult(status -> {
            // 이번 실행에서 본 것은 0, 못 본 것은 +1 (이미 끝난 결말 — 처리 중인 것은 세지 않는다).
            jdbc.update("""
                    UPDATE migration_item SET missing_streak = CASE WHEN last_seen_run = ? THEN 0 ELSE missing_streak + 1 END
                     WHERE job_id = ? AND status IN ('COMPLETED', 'SKIPPED', 'DEAD_LETTER')
                       AND (last_seen_run IS DISTINCT FROM ? OR missing_streak <> 0)
                    """, runId, jobId, runId);
            // 원본에 다시 나타난 후보는 빠진다.
            jdbc.update("""
                    DELETE FROM migration_delete_candidate c USING migration_item i
                     WHERE c.job_id = ? AND i.job_id = c.job_id AND i.id = c.item_id AND i.last_seen_run = ?
                       AND c.status = 'PENDING'
                    """, jobId, runId);
        });
        MigrationJob job = jobs.findById(jobId).orElseThrow();
        // 2회 연속 못 본 이관 문서 → 후보(이미 후보·복원 존중 행은 건너뛴다).
        List<Map<String, Object>> fresh = jdbc.queryForList("""
                SELECT i.id, i.external_object_id, i.target_page_id FROM migration_item i
                 WHERE i.job_id = ? AND i.missing_streak >= ? AND i.status = 'COMPLETED' AND i.target_page_id IS NOT NULL
                   AND NOT EXISTS (SELECT 1 FROM migration_delete_candidate c WHERE c.job_id = i.job_id AND c.item_id = i.id)
                 ORDER BY i.id
                """, jobId, STREAK);
        for (Map<String, Object> row : fresh) {
            String external = (String) row.get("external_object_id");
            jdbc.update("""
                    INSERT INTO migration_delete_candidate (job_id, item_id, external_object_id, target_page_id, import_key,
                                                            status, detected_at)
                    VALUES (?, ?, ?, ?, ?, 'PENDING', ?) ON CONFLICT DO NOTHING
                    """, jobId, row.get("id"), external, row.get("target_page_id"),
                    ImportKeys.page(job.getProvider(), job.getSourceInstanceId(), external), Timestamp.from(now));
            issues.record(jobId, ((Number) row.get("id")).longValue(), MigrationIssueSeverity.WARNING, SOURCE_DELETED,
                    "page:" + external);
        }
        // 휴지통으로 보낸 뒤 사람이 되살린 문서 — 복원을 존중한다(E-2.13).
        List<Map<String, Object>> trashed = jdbc.queryForList(
                "SELECT item_id, target_page_id FROM migration_delete_candidate WHERE job_id = ? AND status = 'TRASHED'",
                jobId);
        for (Map<String, Object> row : trashed) {
            Long pageId = (Long) row.get("target_page_id");
            if (pageId != null) {
                existence.forget(pageId);
                if (existence.exists(job.getRequestedBy(), pageId)) {
                    jdbc.update("""
                            UPDATE migration_delete_candidate SET status = 'RESTORED', decided_at = ?,
                                   note = '사람이 휴지통에서 복원 — 다시 보내지 않는다'
                             WHERE job_id = ? AND item_id = ?
                            """, Timestamp.from(now), jobId, row.get("item_id"));
                }
            }
        }
        Long candidates = jdbc.queryForObject(
                "SELECT count(*) FROM migration_delete_candidate WHERE job_id = ? AND status = 'PENDING'", Long.class,
                jobId);
        long changed = touched;
        Long seen = jdbc.queryForObject("SELECT count(*) FROM migration_item WHERE job_id = ? AND last_seen_run = ?",
                Long.class, jobId, runId);
        jdbc.update("UPDATE migration_run SET discovered = ?, changed = ?, deleted_candidates = ? WHERE id = ?",
                seen, changed, candidates, runId);
        log.info("델타 순회 완료: job={} run={} 본 문서={} 다시 돌릴 문서={} 삭제 후보={}", jobId, runId, seen, changed,
                candidates);
    }

    public CandidatePage candidates(long userId, long jobId, Long after, int limit) {
        jobService.requireJobAccess(userId, jobId);
        int size = Math.max(1, Math.min(limit, 500));
        List<Candidate> rows = jdbc.query("""
                SELECT item_id, external_object_id, title, target_page_id, status, detected_at
                  FROM migration_delete_candidate WHERE job_id = ? AND item_id > ? ORDER BY item_id LIMIT ?
                """, (rs, n) -> new Candidate(rs.getLong(1), rs.getString(2), rs.getString(3),
                rs.getObject(4, Long.class), rs.getString(5), instant(rs.getTimestamp(6))),
                jobId, after == null ? 0 : after, size);
        Long total = jdbc.queryForObject("SELECT count(*) FROM migration_delete_candidate WHERE job_id = ?", Long.class,
                jobId);
        long pending = pendingCount(jobId);
        long threshold = guardThreshold(jobId);
        return new CandidatePage(rows, total == null ? 0 : total, rows.size() == size ? rows.get(rows.size() - 1).id() : null,
                pending > threshold, threshold);
    }

    /** 관리자 승인 → 위키 휴지통(옵션 propagateDeletes=TRASH일 때만). */
    public Approval approve(long userId, long jobId, List<Long> ids, boolean all, boolean confirmLargeDelete) {
        MigrationJob job = jobService.requireJobAccess(userId, jobId);
        if (!"TRASH".equals(MigrationJobOptions.parse(job.getOptionsJson()).propagateDeletes())) {
            throw new ConflictException("이 작업은 삭제를 보고만 합니다 — 삭제 전파(propagateDeletes=TRASH)가 꺼져 있습니다");
        }
        if (!all && (ids == null || ids.isEmpty())) {
            throw new IllegalArgumentException("승인할 후보(ids) 또는 전체(all)를 지정하세요");
        }
        List<Map<String, Object>> rows = all
                ? jdbc.queryForList("""
                    SELECT item_id, target_page_id, import_key FROM migration_delete_candidate
                     WHERE job_id = ? AND status = 'PENDING' ORDER BY item_id""", jobId)
                : jdbc.queryForList("""
                    SELECT item_id, target_page_id, import_key FROM migration_delete_candidate
                     WHERE job_id = ? AND status = 'PENDING' AND item_id = ANY(?) ORDER BY item_id""", jobId,
                    ids.toArray(new Long[0]));
        if (rows.size() > guardThreshold(jobId) && !confirmLargeDelete) {
            throw new ConflictException("삭제 후보가 많습니다(" + rows.size() + "건) — 대량 삭제 확인(confirmLargeDelete)이 필요합니다");
        }
        long trashed = 0;
        long rejected = 0;
        Instant now = Instant.now();
        for (Map<String, Object> row : rows) {
            Long pageId = (Long) row.get("target_page_id");
            Object itemId = row.get("item_id");
            jdbc.update("UPDATE migration_delete_candidate SET status = 'APPROVED', decided_at = ? WHERE job_id = ? AND item_id = ?",
                    Timestamp.from(now), jobId, itemId);
            try {
                WikiImportApi.Trashed result = wiki.trashPage(job.getRequestedBy(), pageId, (String) row.get("import_key"),
                        false);
                existence.forget(pageId);
                jdbc.update("""
                        UPDATE migration_delete_candidate SET status = 'TRASHED', note = ?, decided_at = ?
                         WHERE job_id = ? AND item_id = ?
                        """, result.outcome(), Timestamp.from(now), jobId, itemId);
                trashed++;
            } catch (MigrationStageException e) {
                if (WikiImportCodes.UNAVAILABLE.equals(e.getCode()) || e.getKind() == MigrationStageException.Kind.THROTTLED) {
                    jdbc.update("UPDATE migration_delete_candidate SET status = 'PENDING' WHERE job_id = ? AND item_id = ?",
                            jobId, itemId);
                    throw new ServiceUnavailableException("위키에 연결할 수 없습니다 — 남은 후보는 그대로 둡니다");
                }
                // 사람이 만든 문서·키 불일치·사람 하위 문서 — 보내지 않고 이슈로 남긴다.
                jdbc.update("""
                        UPDATE migration_delete_candidate SET status = 'REJECTED', note = ?, decided_at = ?
                         WHERE job_id = ? AND item_id = ?
                        """, e.getCode(), Timestamp.from(now), jobId, itemId);
                issues.record(jobId, ((Number) itemId).longValue(), MigrationIssueSeverity.WARNING, DELETE_REFUSED,
                        "page-target:" + pageId);
                rejected++;
            }
        }
        return new Approval(rows.size(), trashed, rejected);
    }

    private long pendingCount(long jobId) {
        Long pending = jdbc.queryForObject(
                "SELECT count(*) FROM migration_delete_candidate WHERE job_id = ? AND status = 'PENDING'", Long.class,
                jobId);
        return pending == null ? 0 : pending;
    }

    /** 대량 삭제 가드 — 잡 문서의 2% 또는 1,000건 중 작은 값(D-07). */
    long guardThreshold(long jobId) {
        Long pages = jdbc.queryForObject(
                "SELECT COALESCE(sum(n), 0) FROM migration_job_counter WHERE job_id = ? AND kind = 'PAGE'", Long.class,
                jobId);
        long byRatio = (long) Math.ceil((pages == null ? 0 : pages) * GUARD_RATIO);
        return Math.max(1, Math.min(byRatio, GUARD_MAX));
    }

    private static boolean needsSecret(MigrationProvider provider) {
        return provider == MigrationProvider.CONFLUENCE_DC || provider == MigrationProvider.NOTION;
    }

    private static Instant instant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    @SuppressWarnings("unused")
    private static List<Long> longs(List<?> values) {
        List<Long> out = new ArrayList<>();
        values.forEach(v -> out.add(((Number) v).longValue()));
        return out;
    }
}
