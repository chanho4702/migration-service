package com.platform.migrationservice.migration;

import com.platform.common.error.ConflictException;
import com.platform.common.error.ServiceUnavailableException;
import com.platform.migrationservice.migration.dto.MigrationItemSelection;
import com.platform.migrationservice.migration.dto.MigrationItemsAffected;
import com.platform.migrationservice.migration.dto.MigrationReconciliationResponse;
import com.platform.migrationservice.migration.model.MigrationItemStatus;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.secret.MigrationSecretCipher;
import com.platform.migrationservice.migration.verify.MigrationReconciliationService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.util.ArrayList;
import java.util.List;

/**
 * W5 운영 조작 — 데드레터 재시도·건너뛰기(AC-5.3), 원본 비밀 다시 넣기, 대조 리포트.
 */
@Service
@RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class MigrationRecoveryService {

    private final MigrationJobService jobs;
    private final MigrationJobRepository jobRepository;
    private final MigrationSourceRepository sources;
    private final MigrationSecretCipher secrets;
    private final MigrationReconciliationService reconciliation;
    private final JdbcTemplate jdbc;
    private final com.platform.migrationservice.migration.worker.MigrationFinalizer finalizer;

    /**
     * 데드레터 항목을 처음부터 다시 돌린다(시도 수 0, 단계는 그대로 — 실패한 단계부터 잇는다). 끝난 잡이면 다시 연다.
     * 그 문서의 데드레터 첨부도 함께 대기로 되돌린다. 원본 비밀을 파기한 잡이면 409(먼저 다시 넣는다).
     */
    @Transactional
    public MigrationItemsAffected retry(long userId, long jobId, MigrationItemSelection selection) {
        MigrationJob job = jobs.requireJobAccess(userId, jobId);
        finalizer.requireNotFinalizing(jobId);
        if (job.getStatus() == MigrationJobStatus.PENDING || job.getStatus() == MigrationJobStatus.CANCELLED) {
            throw new ConflictException("이 작업은 재시도할 수 없습니다: " + job.getStatus());
        }
        if (needsSecret(job) && sources.findById(jobId).map(MigrationSource::getAuthToken).orElse(null) == null) {
            throw new ConflictException("원본 자격증명을 파기한 작업입니다 — 먼저 원본 자격증명을 다시 넣으세요");
        }
        List<Long> ids = select(jobId, selection, List.of(MigrationItemStatus.DEAD_LETTER));
        if (ids.isEmpty()) {
            return new MigrationItemsAffected(0, job.getStatus().name());
        }
        int affected = jdbc.execute((java.sql.Connection con) -> {
            try (var ps = con.prepareStatement("""
                    UPDATE migration_item SET status = 'PENDING', ready_at = 'epoch', retry_count = 0,
                           dead_lettered_at = NULL, deferred_since = NULL, updated_at = now(),
                           lock_version = lock_version + 1
                     WHERE job_id = ? AND id = ANY(?) AND status = 'DEAD_LETTER'
                    """)) {
                ps.setLong(1, jobId);
                ps.setArray(2, array(con, ids));
                return ps.executeUpdate();
            }
        });
        jdbc.execute((java.sql.Connection con) -> {
            try (var ps = con.prepareStatement("""
                    UPDATE migration_blob SET status = 'PENDING', ready_at = 'epoch', retry_count = 0,
                           dead_lettered_at = NULL, session_attempts = 0, updated_at = now(),
                           lock_version = lock_version + 1
                     WHERE job_id = ? AND item_id = ANY(?) AND status = 'DEAD_LETTER'
                    """)) {
                ps.setLong(1, jobId);
                ps.setArray(2, array(con, ids));
                return ps.executeUpdate();
            }
        });
        MigrationJob locked = jobRepository.findByIdForUpdate(jobId).orElseThrow();
        if (locked.getStatus().isTerminal()) {
            locked.reopen();
            jobRepository.saveAndFlush(locked);
        }
        log.info("event=migration.retry kind=items actor={} jobId={} selector={} affected={}", userId, jobId,
                describe(selection), affected);
        return new MigrationItemsAffected(affected, locked.getStatus().name());
    }

    /** 사유와 함께 건너뛴다(승인된 손실). 실패로 끝난 잡에 데드레터가 더 없으면 "경고와 함께 완료"로 고친다. */
    @Transactional
    public MigrationItemsAffected skip(long userId, long jobId, MigrationItemSelection selection) {
        MigrationJob job = jobs.requireJobAccess(userId, jobId);
        finalizer.requireNotFinalizing(jobId);
        if (selection.reason() == null || selection.reason().isBlank()) {
            throw new IllegalArgumentException("건너뛰는 사유를 입력하세요");
        }
        List<Long> ids = select(jobId, selection, List.of(MigrationItemStatus.DEAD_LETTER,
                MigrationItemStatus.RETRY_WAIT, MigrationItemStatus.DEFERRED, MigrationItemStatus.PENDING));
        if (ids.isEmpty()) {
            return new MigrationItemsAffected(0, job.getStatus().name());
        }
        String reason = selection.reason().trim();
        int affected = jdbc.execute((java.sql.Connection con) -> {
            try (var ps = con.prepareStatement("""
                    UPDATE migration_item SET status = 'SKIPPED', skip_reason = ?, dead_lettered_at = NULL,
                           updated_at = now(), lock_version = lock_version + 1
                     WHERE job_id = ? AND id = ANY(?)
                       AND status IN ('DEAD_LETTER', 'RETRY_WAIT', 'DEFERRED', 'PENDING')
                    """)) {
                ps.setString(1, reason.length() <= 500 ? reason : reason.substring(0, 500));
                ps.setLong(2, jobId);
                ps.setArray(3, array(con, ids));
                return ps.executeUpdate();
            }
        });
        jdbc.execute((java.sql.Connection con) -> {
            try (var ps = con.prepareStatement("""
                    UPDATE migration_blob SET status = 'SKIPPED', skip_reason = 'PAGE_SKIPPED', dead_lettered_at = NULL,
                           updated_at = now(), lock_version = lock_version + 1
                     WHERE job_id = ? AND item_id = ANY(?) AND status IN ('DEAD_LETTER', 'RETRY_WAIT', 'DEFERRED', 'PENDING')
                    """)) {
                ps.setLong(1, jobId);
                ps.setArray(2, array(con, ids));
                return ps.executeUpdate();
            }
        });
        MigrationJob locked = jobRepository.findByIdForUpdate(jobId).orElseThrow();
        if (locked.getStatus() == MigrationJobStatus.FAILED) {
            Long dead = jdbc.queryForObject(
                    "SELECT COALESCE(sum(n), 0) FROM migration_job_counter WHERE job_id = ? AND kind = 'PAGE' "
                            + "AND status = 'DEAD_LETTER'", Long.class, jobId);
            if (dead != null && dead == 0) {
                locked.settleWithWarnings();
                jobRepository.saveAndFlush(locked);
            }
        }
        log.info("event=migration.skip kind=items actor={} jobId={} selector={} affected={}", userId, jobId,
                describe(selection), affected);
        return new MigrationItemsAffected(affected, locked.getStatus().name());
    }

    @Transactional
    public void replaceCredentials(long userId, long jobId, String secret) {
        jobs.requireJobAccess(userId, jobId);
        if (!secrets.isConfigured()) {
            throw new ServiceUnavailableException(
                    "이관 비밀 키(MIGRATION_SECRET_KEY)가 설정되지 않아 원본 자격증명을 저장할 수 없습니다 — 운영자에게 문의하세요");
        }
        MigrationSource source = sources.findById(jobId)
                .orElseThrow(() -> new ConflictException("이 작업에는 원본 정보가 없습니다"));
        source.replaceCredentials(secret);
        sources.save(source);
    }

    /** 대조 리포트. 없으면 계산을 시작하고 RUNNING을 돌려준다. refresh면 다시 계산한다. 끝나지 않은 잡은 409. */
    public MigrationReconciliationResponse reconciliation(long userId, long jobId, boolean refresh) {
        MigrationJob job = jobs.requireJobAccess(userId, jobId);
        if (!job.getStatus().isTerminal() || job.getStatus() == MigrationJobStatus.CANCELLED) {
            throw new ConflictException("끝난 작업만 대조할 수 있습니다: " + job.getStatus());
        }
        MigrationReconciliationService.Report report = refresh
                ? reconciliation.start(jobId)
                : reconciliation.latest(jobId).orElseGet(() -> reconciliation.start(jobId));
        return toResponse(report);
    }

    public String reconciliationCsv(long userId, long jobId) {
        jobs.requireJobAccess(userId, jobId);
        MigrationReconciliationService.Report report = reconciliation.latest(jobId)
                .filter(r -> "READY".equals(r.status()))
                .orElseThrow(() -> new ConflictException("대조 리포트가 아직 준비되지 않았습니다"));
        return reconciliation.csv(report);
    }

    static MigrationReconciliationResponse toResponse(MigrationReconciliationService.Report report) {
        List<MigrationReconciliationResponse.Row> rows = new ArrayList<>();
        report.rows().forEach(r -> rows.add(new MigrationReconciliationResponse.Row(r.metric(), r.source(),
                r.ledgerDone(), r.ledgerDeadLetter(), r.ledgerSkipped(), r.wiki(), r.gap())));
        return new MigrationReconciliationResponse(report.status(), report.generatedAt(), rows, report.gapCount(),
                report.explained(), report.error());
    }

    private List<Long> select(long jobId, MigrationItemSelection selection, List<MigrationItemStatus> allowed) {
        String statuses = allowed.stream().map(s -> "'" + s.name() + "'").reduce((a, b) -> a + "," + b).orElseThrow();
        if (selection.ids() != null && !selection.ids().isEmpty()) {
            return jdbc.execute((java.sql.Connection con) -> {
                try (var ps = con.prepareStatement("SELECT id FROM migration_item WHERE job_id = ? AND id = ANY(?) "
                        + "AND status IN (" + statuses + ")")) {
                    ps.setLong(1, jobId);
                    ps.setArray(2, array(con, selection.ids()));
                    List<Long> found = new ArrayList<>();
                    try (var rs = ps.executeQuery()) {
                        while (rs.next()) {
                            found.add(rs.getLong(1));
                        }
                    }
                    return found;
                }
            });
        }
        if (selection.filter() == null) {
            throw new IllegalArgumentException("대상 항목(ids) 또는 조건(filter)을 지정하세요");
        }
        StringBuilder sql = new StringBuilder("SELECT id FROM migration_item WHERE job_id = ? AND status IN (")
                .append(statuses).append(")");
        List<Object> args = new ArrayList<>(List.of(jobId));
        if (selection.filter().status() != null) {
            sql.append(" AND status = ?");
            args.add(selection.filter().status().name());
        }
        if (selection.filter().code() != null && !selection.filter().code().isBlank()) {
            sql.append(" AND last_error_code = ?");
            args.add(selection.filter().code());
        }
        sql.append(" ORDER BY id LIMIT 100000");
        return jdbc.queryForList(sql.toString(), Long.class, args.toArray());
    }

    private static String describe(MigrationItemSelection selection) {
        return "ids=" + (selection.ids() == null ? 0 : selection.ids().size())
                + (selection.filter() == null ? "" : ",code=" + selection.filter().code() + ",status="
                + selection.filter().status());
    }

    private static boolean needsSecret(MigrationJob job) {
        return job.getProvider() == MigrationProvider.CONFLUENCE_DC || job.getProvider() == MigrationProvider.NOTION;
    }

    private static Array array(java.sql.Connection con, List<Long> ids) throws java.sql.SQLException {
        return con.createArrayOf("bigint", ids.toArray());
    }
}
