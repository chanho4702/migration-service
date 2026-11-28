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
            // 옮길 곳이 위키에 없다 — 표시를 남겨 다음 델타·재실행이 다시 시도한다(78 #2). 순번만 맞춘다.
            issues.add(MigrationStageIssue.warning(NOT_APPLIED, "page:" + work.externalObjectId()));
            pageWriter.resequence(work.requestedBy(), pageId, work.siblingOrder());
            return;
        }
        try {
            // 자리는 move의 position 하나로(BE2 E-2.11) — 위키는 이동 때 양쪽 형제를 1..n으로 다시 매기므로, 뒤이어
            // PUT /order에 원본 순번(정렬 키)을 넣으면 엉뚱한 자리로 간다. position은 새 부모의 트리 형제(블로그 제외)
            // 목록에서 0부터의 자리 — 원장에서 같은 부모 아래 이미 자리 잡은 형제 중 원본 순서가 앞선 수로 센다.
            // 위키에만 있는 형제(사람이 만든 문서)는 세지 않는다 — 그들끼리의 상대 순서는 그대로다.
            wiki.movePage(work.requestedBy(), pageId, parentId, position(work, parentId), null);
        } catch (MigrationStageException exception) {
            if (exception.isRetryable() || !(WikiImportCodes.CONFLICT.equals(exception.getCode())
                    || WikiImportCodes.NOT_FOUND.equals(exception.getCode())
                    || WikiImportCodes.REJECTED.equals(exception.getCode()))) {
                throw exception;
            }
            // 본문은 제대로 옮겨졌고 계층만 다르다 — 문서를 데드레터로 보내지 않는다(78 #2 결정). 대신 표시를 남겨 다음
            // 델타·재실행이 다시 시도하고, 남은 표시가 잡 결말을 COMPLETED_WITH_WARNINGS로 만든다(MigrationWorkerService).
            log.warn("문서 이동을 반영하지 못했다: job={} item={} code={}", work.jobId(), work.itemId(),
                    exception.getCode());
            issues.add(MigrationStageIssue.warning(NOT_APPLIED, "page:" + work.externalObjectId()));
            return;
        }
        clear(work);
    }

    /**
     * 원본 순서가 없으면 null(맨 뒤). 스페이스 루트로 옮기는데 잡이 원본 스페이스 여럿을 대상 스페이스 여럿으로 나누면
     * (사이트 내보내기) 원장의 루트 형제가 어느 대상 스페이스의 것인지 원장만으로는 모른다 — 다른 스페이스의 루트까지
     * 세면 자리가 밀리므로(77 #3) 세지 않고 맨 뒤로 둔다.
     */
    Integer position(MigrationStageWork work, Long parentId) {
        if (work.siblingOrder() == null) {
            return null;
        }
        if (parentId == null && multiSpace(work.jobId())) {
            return null;
        }
        Integer before = jdbc.queryForObject("""
                SELECT count(*) FROM migration_item s, migration_item me
                 WHERE me.job_id = ? AND me.id = ?
                   AND s.job_id = me.job_id AND s.id <> me.id
                   AND s.parent_external_id IS NOT DISTINCT FROM me.parent_external_id
                   AND s.target_page_id IS NOT NULL AND NOT s.move_pending
                   AND s.sibling_order IS NOT NULL AND s.sibling_order < ?
                """, Integer.class, work.jobId(), work.itemId(), work.siblingOrder());
        return before == null ? 0 : before;
    }

    private boolean multiSpace(long jobId) {
        Integer spaces = jdbc.queryForObject("""
                SELECT count(DISTINCT COALESCE(target_space_id::text, create_space_key))
                  FROM migration_space_mapping WHERE job_id = ?
                """, Integer.class, jobId);
        return spaces != null && spaces > 1;
    }

    /** 표시를 끈다(옮겼거나, 문서를 지금 부모 아래 새로 만들었다 — 77 #4). 켜져 있을 때만 쓴다. */
    public void clear(MigrationStageWork work) {
        jdbc.update("UPDATE migration_item SET move_pending = false WHERE job_id = ? AND id = ? AND move_pending",
                work.jobId(), work.itemId());
    }
}
