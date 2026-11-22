-- WIKI-2 W6 — 증분 델타(실행 모델·변경 판정·삭제 감지).

-- 실행(run): 잡 하나에 FULL 1회 + DELTA 여러 번. 원장 항목은 실행과 무관하게 source_key 기준으로 유지된다.
CREATE TABLE migration_run (
    id            BIGSERIAL    PRIMARY KEY,
    job_id        BIGINT       NOT NULL REFERENCES migration_job (id) ON DELETE CASCADE,
    type          VARCHAR(8)   NOT NULL,
    status        VARCHAR(32)  NOT NULL,
    started_at    TIMESTAMPTZ  NOT NULL,
    completed_at  TIMESTAMPTZ,
    discovered    BIGINT       NOT NULL DEFAULT 0,
    changed       BIGINT       NOT NULL DEFAULT 0,
    deleted_candidates BIGINT  NOT NULL DEFAULT 0,
    CONSTRAINT chk_migration_run_type CHECK (type IN ('FULL', 'DELTA'))
);
CREATE INDEX idx_migration_run_job ON migration_run (job_id, id);

-- 삭제 감지: 마지막으로 원본 목록에서 본 실행, 연속으로 못 본 횟수(2회 연속이어야 후보 — 권한·색인 지연 오판 방지).
ALTER TABLE migration_item ADD COLUMN last_seen_run BIGINT;
ALTER TABLE migration_item ADD COLUMN missing_streak INTEGER NOT NULL DEFAULT 0 CHECK (missing_streak >= 0);

-- 삭제 후보(D-07). 기본은 보고만, 잡 옵션 propagateDeletes=TRASH일 때 관리자 승인으로 위키 휴지통에 보낸다.
-- RESTORED = 휴지통으로 보냈는데 사람이 되살렸다 — 다음 델타가 다시 보내지 않는다(E-2.13 반복 방지).
CREATE TABLE migration_delete_candidate (
    job_id              BIGINT        NOT NULL REFERENCES migration_job (id) ON DELETE CASCADE,
    item_id             BIGINT        NOT NULL,
    external_object_id  VARCHAR(512)  NOT NULL,
    title               VARCHAR(512),
    target_page_id      BIGINT,
    import_key          VARCHAR(256),
    status              VARCHAR(16)   NOT NULL,
    detected_at         TIMESTAMPTZ   NOT NULL,
    decided_at          TIMESTAMPTZ,
    note                VARCHAR(256),
    PRIMARY KEY (job_id, item_id),
    CONSTRAINT chk_migration_delete_candidate_status
        CHECK (status IN ('PENDING', 'APPROVED', 'TRASHED', 'REJECTED', 'RESTORED'))
);
CREATE INDEX idx_migration_delete_candidate_status ON migration_delete_candidate (job_id, status, item_id);
