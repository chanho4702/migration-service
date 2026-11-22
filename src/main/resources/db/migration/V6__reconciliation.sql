-- WIKI-2 W5 — 검증·대조 리포트·링크 정리 체크포인트.

-- 대조 리포트(잡당 최신 1건). 계산은 비동기라 상태를 둔다. rows_json = [{metric, source, ledgerDone,
-- ledgerDeadLetter, ledgerSkipped, wiki, gap}], 차이 표본은 이슈 원장(RECONCILIATION_GAP)에 남는다.
CREATE TABLE migration_reconciliation (
    job_id        BIGINT       PRIMARY KEY REFERENCES migration_job (id) ON DELETE CASCADE,
    status        VARCHAR(16)  NOT NULL,
    rows_json     TEXT,
    gap_count     BIGINT       NOT NULL DEFAULT 0,
    explained     BOOLEAN      NOT NULL DEFAULT false,
    error         VARCHAR(256),
    started_at    TIMESTAMPTZ  NOT NULL,
    generated_at  TIMESTAMPTZ,
    CONSTRAINT chk_migration_reconciliation_status CHECK (status IN ('RUNNING', 'READY', 'FAILED'))
);

-- 대조는 원장과 위키 키셋을 대상 id 순서로 병합한다 — 정렬된 순회가 인덱스로 나와야 메모리가 일정하다.
CREATE INDEX idx_migration_object_map_job_target ON migration_object_map (last_job_id, target_page_id)
    WHERE target_page_id IS NOT NULL;
CREATE INDEX idx_migration_blob_target ON migration_blob (job_id, target_attachment_id)
    WHERE target_attachment_id IS NOT NULL;
