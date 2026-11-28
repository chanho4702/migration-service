-- WIKI-2 리뷰 반영(Codex 60·63·64) — BE1 몫 스키마를 한 번에(V9만 배정됨).
--
-- 1. 내구성 마감(64 #2): 항목이 다 끝나도 잡은 RUNNING으로 두고 finalize_phase를 LINK_FIXUP → RECONCILING →
--    REINDEXING 순으로 원장에서 돈다. 단계는 노드 간 점유(owner·claim token·lease)로 펜싱하고, 크래시하면 lease 만료 뒤
--    다른 노드가 이어받는다. 결말(finalize_outcome)은 소진 시점에 정하고, 마지막 펜싱 트랜잭션에서만 status를 terminal로
--    바꾸며 그때 원본 자격증명을 파기한다. 상태 CHECK는 바꾸지 않는다(프론트 상태 아이콘 그대로, '마무리 중'은 phase로).
-- 2. 스테이징 실측 크기(63 P2): 원본이 알려 준 크기와 실제 바이트가 다르면 재시도가 틀린 길이·파트 경계로 보낸다.
-- 3. 발견 펜싱(64 #10): 넘겨받을 때마다 새 토큰 — 늦게 돌아온 옛 노드의 배치·커서 저장을 버린다.

ALTER TABLE migration_job
    ADD COLUMN finalize_phase            VARCHAR(16),
    ADD COLUMN finalize_outcome          VARCHAR(32),
    ADD COLUMN finalize_ready_at         TIMESTAMPTZ,
    ADD COLUMN finalize_owner            VARCHAR(64),
    ADD COLUMN finalize_claim_token      VARCHAR(36),
    ADD COLUMN finalize_lease_expires_at TIMESTAMPTZ,
    ADD COLUMN finalize_attempt          INTEGER      NOT NULL DEFAULT 0 CHECK (finalize_attempt >= 0),
    ADD COLUMN finalize_last_error_code  VARCHAR(128),
    ADD COLUMN finalize_started_at       TIMESTAMPTZ,
    ADD COLUMN discovery_token           VARCHAR(36);

ALTER TABLE migration_job ADD CONSTRAINT chk_migration_job_finalize_phase
    CHECK (finalize_phase IS NULL OR finalize_phase IN ('LINK_FIXUP', 'RECONCILING', 'REINDEXING'));
ALTER TABLE migration_job ADD CONSTRAINT chk_migration_job_finalize_outcome
    CHECK (finalize_outcome IS NULL OR finalize_outcome IN ('COMPLETED', 'COMPLETED_WITH_WARNINGS', 'FAILED'));
-- 단계가 있으면 결말·준비 시각도 있고, RUNNING에서만 돈다.
ALTER TABLE migration_job ADD CONSTRAINT chk_migration_job_finalizing
    CHECK (finalize_phase IS NULL
        OR (status = 'RUNNING' AND finalize_outcome IS NOT NULL AND finalize_ready_at IS NOT NULL));
-- 점유 세 칸은 함께 있거나 함께 없다.
ALTER TABLE migration_job ADD CONSTRAINT chk_migration_job_finalize_lease
    CHECK ((finalize_owner IS NULL) = (finalize_claim_token IS NULL)
       AND (finalize_owner IS NULL) = (finalize_lease_expires_at IS NULL));

CREATE INDEX idx_migration_job_finalize ON migration_job (finalize_ready_at, finalize_lease_expires_at, id)
    WHERE status = 'RUNNING' AND finalize_phase IS NOT NULL;

ALTER TABLE migration_blob ADD COLUMN staged_size BIGINT CHECK (staged_size >= 0);
