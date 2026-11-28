package com.platform.migrationservice.migration.delta;

import com.platform.migrationservice.migration.confluence.ImportedPageWriter;
import com.platform.migrationservice.migration.worker.MigrationStageIssue;
import com.platform.migrationservice.migration.worker.MigrationStageWork;
import com.platform.migrationservice.wiki.WikiImportApi;
import com.platform.migrationservice.wiki.WikiImportCodes;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 델타가 원본의 문서 이동을 위키에 반영한다(Codex 72 #9). 델타 intake가 부모가 바뀐 끝난 항목에 {@code move_pending}을
 * 켜고 다시 돌리면, 각 공급자의 RESOLVE가 본문 처리 뒤 {@link #place}를 부른다. 부모 쪽 항목이 아직 처리 중이면
 * RESOLVE의 부모 대기(DEFERRED)가 먼저 걸리므로 부모가 먼저 옮겨진다.
 *
 * <p>표시가 없는 항목은 예전처럼 순번만 맞춘다 — 원본이 그대로인데 사람이 위키에서 옮긴 문서를 되돌리지 않는다.</p>
 *
 * <p>이동을 못 한 경우(위키가 409 — 순환·버전 충돌, 404 — 대상 부모 없음, 또는 원본 부모를 위키에서 못 찾음)는 문서를
 * 실패시키지 않고 {@link #NOT_APPLIED} 경고로 남긴다. 그 밖의 실패(위키 장애·속도 제한)는 그대로 올려 재시도에 맡긴다.</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PageMoves {

    public static final String NOT_APPLIED = "DELTA_PAGE_MOVED_NOT_APPLIED";

    private final JdbcTemplate jdbc;
    private final WikiImportApi wiki;

    /** 이 항목에 반영할 이동이 남아 있는가. */
    public boolean pending(MigrationStageWork work) {
        List<Boolean> rows = jdbc.queryForList(
                "SELECT move_pending FROM migration_item WHERE job_id = ? AND id = ?", Boolean.class,
                work.jobId(), work.itemId());
        return !rows.isEmpty() && Boolean.TRUE.equals(rows.get(0));
    }

    /**
     * 이동이 남아 있으면 옮기고(부모가 원본 루트면 {@code root=true}·{@code parentId=null}), 아니면 순번만 맞춘다.
     *
     * @param parentFound 원본 부모를 위키에서 찾았거나 원본이 루트다. false면 옮길 곳이 없다(경고).
     */
    public void place(MigrationStageWork work, long pageId, Long parentId, boolean parentFound,
                      ImportedPageWriter pageWriter, List<MigrationStageIssue> issues) {
        if (!pending(work)) {
            pageWriter.resequence(work.requestedBy(), pageId, work.siblingOrder());
            return;
        }
        if (!parentFound) {
            issues.add(MigrationStageIssue.warning(NOT_APPLIED, "page:" + work.externalObjectId()));
            clear(work);
            pageWriter.resequence(work.requestedBy(), pageId, work.siblingOrder());
            return;
        }
        try {
            // 자리는 위키가 맨 뒤로 두고(position=null), 형제 순번은 다른 문서와 같은 길(PUT /order)로 맞춘다 —
            // 원본 순번(sibling_order)은 형제 목록의 자리 번호가 아니라 정렬 키다.
            wiki.movePage(work.requestedBy(), pageId, parentId, null, null);
            pageWriter.resequence(work.requestedBy(), pageId, work.siblingOrder());
        } catch (MigrationStageException exception) {
            if (exception.isRetryable() || !(WikiImportCodes.CONFLICT.equals(exception.getCode())
                    || WikiImportCodes.NOT_FOUND.equals(exception.getCode())
                    || WikiImportCodes.REJECTED.equals(exception.getCode()))) {
                throw exception;
            }
            log.warn("문서 이동을 반영하지 못했다: job={} item={} code={}", work.jobId(), work.itemId(),
                    exception.getCode());
            issues.add(MigrationStageIssue.warning(NOT_APPLIED, "page:" + work.externalObjectId()));
        }
        clear(work);
    }

    private void clear(MigrationStageWork work) {
        jdbc.update("UPDATE migration_item SET move_pending = false WHERE job_id = ? AND id = ?",
                work.jobId(), work.itemId());
    }
}
