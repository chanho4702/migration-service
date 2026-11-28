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
        // 재오픈·실행 행·발견 점유(RUNNING + lease)를 한 트랜잭션으로(Codex 63) — 커밋 뒤 실행기 제출 전에 죽어도
        // 발견은 RUNNING·lease로 남아 정비 루프(resumeExpired)가 lease 만료 뒤 넘겨받는다. 예전에는 재오픈만 커밋된 채
        // 발견 상태가 이전 값으로 남아 잡이 조기 마감되거나 RUNNING에 묶였다.
        Long runId = tx.execute(status -> {
            MigrationJob locked = jobs.findByIdForUpdate(jobId).orElseThrow();
            if (!locked.getStatus().isTerminal() || locked.getStatus() == MigrationJobStatus.CANCELLED) {
                throw new ConflictException("끝난 작업에만 델타를 돌릴 수 있습니다: " + locked.getStatus());
            }
            locked.reopen();
            jobs.saveAndFlush(locked);
            long id = insertRun(jobId, "DELTA", now);
            if (!discovery.claimDelta(jobId, id, now)) {
                throw new ConflictException("이 작업의 원본 발견이 이미 진행 중입니다");
            }
            return id;
        });
        discovery.launchClaimed(jobId, now, synchronous);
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

    /** 삭제 감지 한 묶음 크기 — 수백만 문서 잡에서도 힙·트랜잭션이 이 크기로 묶인다(Codex 64 #7). */
    static final int CHUNK = 1_000;

    @Override
    public void scanned(long jobId, long runId, Instant now, long touched) {
        // 이번 실행에서 본 것은 0, 못 본 것은 +1 (이미 끝난 결말 — 처리 중인 것은 세지 않는다).
        // id 구간으로 잘라 짧은 트랜잭션 여러 개로 — 한 문장으로 수백만 행을 고치면 잠금·WAL이 한 트랜잭션에 몰린다.
        // 구간은 이 잡의 실제 행으로 자른다(Codex 72 #7) — 전역 시퀀스가 앞 잡들로 10억까지 갔어도 빈 트랜잭션을 돌지 않는다.
        long lower = 0;
        while (true) {
            List<Long> bound = jdbc.queryForList("""
                    SELECT id FROM migration_item WHERE job_id = ? AND id > ? ORDER BY id OFFSET ? LIMIT 1
                    """, Long.class, jobId, lower, CHUNK * 10 - 1);
            Long upper = bound.isEmpty()
                    ? jdbc.queryForObject("SELECT max(id) FROM migration_item WHERE job_id = ? AND id > ?", Long.class,
                    jobId, lower)
                    : bound.get(0);
            if (upper == null) {
                break;
            }
            long from = lower;
            long to = upper;
            tx.executeWithoutResult(status -> jdbc.update("""
                    UPDATE migration_item SET missing_streak = CASE WHEN last_seen_run = ? THEN 0 ELSE missing_streak + 1 END
                     WHERE job_id = ? AND id > ? AND id <= ? AND status IN ('COMPLETED', 'SKIPPED', 'DEAD_LETTER')
                       AND (last_seen_run IS DISTINCT FROM ? OR missing_streak <> 0)
                    """, runId, jobId, from, to, runId));
            if (bound.isEmpty()) {
                break;
            }
            lower = upper;
        }
        // 원본에 다시 나타난 후보는 빠진다(집합 연산 한 번 — 후보 수만큼).
        tx.executeWithoutResult(status -> jdbc.update("""
                DELETE FROM migration_delete_candidate c USING migration_item i
                 WHERE c.job_id = ? AND i.job_id = c.job_id AND i.id = c.item_id AND i.last_seen_run = ?
                   AND c.status = 'PENDING'
                """, jobId, runId));
        MigrationJob job = jobs.findById(jobId).orElseThrow();
        // 2회 연속 못 본 이관 문서 → 후보. 키셋 묶음으로 넣는다 — 목록 전체를 힙에 올리지 않는다.
        long after = 0;
        while (true) {
            List<Map<String, Object>> fresh = jdbc.queryForList("""
                    SELECT i.id, i.external_object_id, i.target_page_id FROM migration_item i
                     WHERE i.job_id = ? AND i.status = 'COMPLETED' AND i.missing_streak >= ? AND i.id > ?
                       AND i.target_page_id IS NOT NULL
                       AND NOT EXISTS (SELECT 1 FROM migration_delete_candidate c WHERE c.job_id = i.job_id AND c.item_id = i.id)
                     ORDER BY i.id LIMIT ?
                    """, jobId, STREAK, after, CHUNK);
            if (fresh.isEmpty()) {
                break;
            }
            List<Object[]> rows = new ArrayList<>(fresh.size());
            for (Map<String, Object> row : fresh) {
                String external = (String) row.get("external_object_id");
                rows.add(new Object[]{jobId, row.get("id"), external, row.get("target_page_id"),
                        ImportKeys.page(job.getProvider(), job.getSourceInstanceId(), external), Timestamp.from(now)});
            }
            tx.executeWithoutResult(status -> jdbc.batchUpdate("""
                    INSERT INTO migration_delete_candidate (job_id, item_id, external_object_id, target_page_id, import_key,
                                                            status, detected_at)
                    VALUES (?, ?, ?, ?, ?, 'PENDING', ?) ON CONFLICT DO NOTHING
                    """, rows));
            for (Map<String, Object> row : fresh) {
                issues.record(jobId, ((Number) row.get("id")).longValue(), MigrationIssueSeverity.WARNING,
                        SOURCE_DELETED, "page:" + row.get("external_object_id"));
            }
            after = ((Number) fresh.get(fresh.size() - 1).get("id")).longValue();
        }
        // 휴지통으로 보낸 뒤 사람이 되살린 문서 — 복원을 존중한다(E-2.13). 존재 확인도 묶음으로(문서마다 왕복하지 않는다).
        long trashedAfter = 0;
        while (true) {
            List<Map<String, Object>> trashed = jdbc.queryForList("""
                    SELECT item_id, target_page_id FROM migration_delete_candidate
                     WHERE job_id = ? AND status = 'TRASHED' AND item_id > ? ORDER BY item_id LIMIT ?
                    """, jobId, trashedAfter, CHUNK);
            if (trashed.isEmpty()) {
                break;
            }
            List<Long> pageIds = trashed.stream().map(row -> (Long) row.get("target_page_id"))
                    .filter(java.util.Objects::nonNull).toList();
            pageIds.forEach(existence::forget);
            java.util.Set<Long> alive = pageIds.isEmpty() ? java.util.Set.of()
                    : new java.util.HashSet<>(wiki.pagesExist(job.getRequestedBy(), pageIds, List.of()).existing());
            List<Object[]> restored = new ArrayList<>();
            for (Map<String, Object> row : trashed) {
                Long pageId = (Long) row.get("target_page_id");
                if (pageId != null && alive.contains(pageId)) {
                    restored.add(new Object[]{Timestamp.from(now), jobId, row.get("item_id")});
                }
            }
            if (!restored.isEmpty()) {
                jdbc.batchUpdate("""
                        UPDATE migration_delete_candidate SET status = 'RESTORED', decided_at = ?,
                               note = '사람이 휴지통에서 복원 — 다시 보내지 않는다'
                         WHERE job_id = ? AND item_id = ?
                        """, restored);
            }
            trashedAfter = ((Number) trashed.get(trashed.size() - 1).get("item_id")).longValue();
        }
        Long candidates = jdbc.queryForObject(
                "SELECT count(*) FROM migration_delete_candidate WHERE job_id = ? AND status = 'PENDING'", Long.class,
                jobId);
        long changed = touched;
        // (job_id, last_seen_run, id) 인덱스(V10)로 센다 — 파티션 풀스캔이 아니다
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

    /**
     * 관리자 승인 → 위키 휴지통(옵션 propagateDeletes=TRASH일 때만).
     *
     * <p>대량 삭제 가드를 <b>먼저</b> 센다(전체 승인이 후보를 힙에 올리기 전에). 처리는 {@value #CHUNK}건 키셋 묶음이다.
     * 상태는 휴지통 호출이 성공한 뒤에야 TRASHED로 바꾼다 — 예전처럼 APPROVED를 먼저 써 두면 그 사이 프로세스가 죽은
     * 후보가 영영 남는다(Codex 63). 휴지통 호출은 import key로 멱등이라 다시 승인하면 그대로 마무리된다. 옛 버전이 남긴
     * APPROVED 행도 대상에 넣는다.</p>
     */
    public Approval approve(long userId, long jobId, List<Long> ids, boolean all, boolean confirmLargeDelete) {
        MigrationJob job = jobService.requireJobAccess(userId, jobId);
        if (!"TRASH".equals(MigrationJobOptions.parse(job.getOptionsJson()).propagateDeletes())) {
            throw new ConflictException("이 작업은 삭제를 보고만 합니다 — 삭제 전파(propagateDeletes=TRASH)가 꺼져 있습니다");
        }
        if (!all && (ids == null || ids.isEmpty())) {
            throw new IllegalArgumentException("승인할 후보(ids) 또는 전체(all)를 지정하세요");
        }
        Long[] selected = all ? null : ids.toArray(new Long[0]);
        Long count = all
                ? jdbc.queryForObject("""
                    SELECT count(*) FROM migration_delete_candidate WHERE job_id = ? AND status IN ('PENDING', 'APPROVED')
                    """, Long.class, jobId)
                : jdbc.queryForObject("""
                    SELECT count(*) FROM migration_delete_candidate
                     WHERE job_id = ? AND status IN ('PENDING', 'APPROVED') AND item_id = ANY(?)
                    """, Long.class, jobId, selected);
        long total = count == null ? 0 : count;
        if (total > guardThreshold(jobId) && !confirmLargeDelete) {
            throw new ConflictException("삭제 후보가 많습니다(" + total + "건) — 대량 삭제 확인(confirmLargeDelete)이 필요합니다");
        }
        long trashed = 0;
        long rejected = 0;
        long processed = 0;
        long after = 0;
        while (true) {
            List<Map<String, Object>> rows = all
                    ? jdbc.queryForList("""
                        SELECT item_id, target_page_id, import_key FROM migration_delete_candidate
                         WHERE job_id = ? AND status IN ('PENDING', 'APPROVED') AND item_id > ? ORDER BY item_id LIMIT ?""",
                        jobId, after, CHUNK)
                    : jdbc.queryForList("""
                        SELECT item_id, target_page_id, import_key FROM migration_delete_candidate
                         WHERE job_id = ? AND status IN ('PENDING', 'APPROVED') AND item_id = ANY(?) AND item_id > ?
                         ORDER BY item_id LIMIT ?""", jobId, selected, after, CHUNK);
            if (rows.isEmpty()) {
                break;
            }
            Instant now = Instant.now();
            for (Map<String, Object> row : rows) {
                Long pageId = (Long) row.get("target_page_id");
                Object itemId = row.get("item_id");
                processed++;
                try {
                    WikiImportApi.Trashed result = wiki.trashPage(job.getRequestedBy(), pageId,
                            (String) row.get("import_key"), false);
                    existence.forget(pageId);
                    jdbc.update("""
                            UPDATE migration_delete_candidate SET status = 'TRASHED', note = ?, decided_at = ?
                             WHERE job_id = ? AND item_id = ?
                            """, result.outcome(), Timestamp.from(now), jobId, itemId);
                    trashed++;
                } catch (MigrationStageException e) {
                    if (WikiImportCodes.UNAVAILABLE.equals(e.getCode())
                            || e.getKind() == MigrationStageException.Kind.THROTTLED) {
                        // 후보는 그대로(PENDING/APPROVED) — 다시 승인하면 이어서 보낸다(휴지통 호출은 멱등)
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
            after = ((Number) rows.get(rows.size() - 1).get("item_id")).longValue();
        }
        return new Approval(processed, trashed, rejected);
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
