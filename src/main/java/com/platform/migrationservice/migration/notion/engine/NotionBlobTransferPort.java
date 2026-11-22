package com.platform.migrationservice.migration.notion.engine;

import com.platform.migrationservice.migration.worker.MigrationStageIssue;
import com.platform.migrationservice.migration.worker.MigrationStageWork;

import java.util.List;

/**
 * 첨부 바이트 전송 포트 — MEDIA_COPY가 부르는 자리. <b>W2 엔진 {@code BlobTransfer}(BE1)가 생기면 그 구현이
 * 이 빈을 대체한다.</b>
 *
 * <p>계약: 이 항목의 blob 원장 행({@code rows})을 받아 전송을 끝내거나(인라인), 다른 풀이 전송 중이면
 * {@code MigrationStageException.deferred("ATTACH_WAIT", …)}로 기다리게 한다. 돌아오면 handler가 원장을 다시
 * 읽어 COMPLETED 행으로 IR을 다시 만든다. 원본 위치는 행의 {@code locatorJson}이다 —
 * 내보내기는 {@code notion-export:p=…}(zip 좌표, {@link NotionExportSessions}로 연다), API는
 * {@code notion-file:…}(전송 직전에 {@code NotionFileSourceResolver}로 새 URL을 받는다).</p>
 *
 * <p>기본 구현({@link Pending})은 아무것도 보내지 않고 "전송 대기" 경고를 남긴다 — 바이트 경로가 없는 동안
 * 첨부는 본문에 "이관되지 않은 요소"로 남고 ERROR 이슈(NOTION_MEDIA_NOT_COPIED)가 함께 보고된다. 빈 결과로
 * 삼켜 첨부 빠진 문서를 성공으로 보이게 하지 않는다.</p>
 */
public interface NotionBlobTransferPort {

    List<MigrationStageIssue> transfer(MigrationStageWork work, List<NotionBlobLedger.BlobRow> rows);

    /** W2 전 기본값. */
    final class Pending implements NotionBlobTransferPort {
        @Override
        public List<MigrationStageIssue> transfer(MigrationStageWork work, List<NotionBlobLedger.BlobRow> rows) {
            return rows.stream()
                    .filter(row -> !row.transferred())
                    .map(row -> MigrationStageIssue.warning(NotionIssues.MEDIA_TRANSFER_PENDING,
                            "blob:" + row.id()))
                    .toList();
        }
    }
}
