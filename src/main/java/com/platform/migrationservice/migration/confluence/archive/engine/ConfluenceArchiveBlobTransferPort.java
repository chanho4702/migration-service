package com.platform.migrationservice.migration.confluence.archive.engine;

import com.platform.migrationservice.migration.worker.MigrationStageIssue;
import com.platform.migrationservice.migration.worker.MigrationStageWork;

import java.util.List;

/**
 * 첨부 바이트 전송 포트 — 아카이브 MEDIA_COPY가 부른다. <b>W2 엔진 {@code BlobTransfer}(BE1)가 이 빈을 대체한다</b>
 * (노션의 {@code NotionBlobTransferPort}와 같은 계약 — W2에서 둘을 한 포트로 합치면 된다).
 *
 * <p>계약: 이 항목의 blob 행을 받아 전송을 끝내거나(인라인), 다른 풀이 전송 중이면
 * {@code MigrationStageException.deferred("ATTACH_WAIT", …)}로 기다리게 한다. 돌아오면 handler가 원장을 다시 읽어
 * COMPLETED 행으로 IR을 다시 만든다. 원본 바이트는 {@link ConfluenceArchiveBlobLedger#refOf}로 참조를 되살려
 * {@link ConfluenceArchiveSessions#reader}의 {@code locate}·{@code openAttachment}로 연다.</p>
 *
 * <p>기본 구현({@link Pending})은 아무것도 보내지 않고 "전송 대기" 경고를 남긴다. 빈 결과로 삼키지 않는다 —
 * blob이 PENDING인 동안 원장 마감 규칙이 잡을 COMPLETED로 닫지 않는다.</p>
 */
public interface ConfluenceArchiveBlobTransferPort {

    List<MigrationStageIssue> transfer(MigrationStageWork work, List<ConfluenceArchiveBlobLedger.BlobRow> rows);

    /** W2 전 기본값. */
    final class Pending implements ConfluenceArchiveBlobTransferPort {
        @Override
        public List<MigrationStageIssue> transfer(MigrationStageWork work,
                                                  List<ConfluenceArchiveBlobLedger.BlobRow> rows) {
            return rows.stream()
                    .filter(row -> !row.transferred())
                    .map(row -> MigrationStageIssue.warning(ConfluenceArchiveIssues.MEDIA_TRANSFER_PENDING,
                            "blob:" + row.id()))
                    .toList();
        }
    }
}
