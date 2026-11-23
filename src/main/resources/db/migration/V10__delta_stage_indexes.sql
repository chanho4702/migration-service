-- V10 (BE4, Codex 63·64 트리아지 67): 델타·관리 조회 인덱스, 대조 lease, 산출물 바이트 카운터.
-- 파티션 원장(migration_item)의 인덱스는 부모에 만든다 — 기존·새 파티션 모두에 전파된다.

-- 64 #7 델타 삭제 감지: "이번 실행에서 본 수"·노션 API 발견(델타면 이번 실행에서 다시 본 항목만 펼친다)
CREATE INDEX idx_migration_item_seen_run ON migration_item (job_id, last_seen_run, id);
-- 64 #7 2회 연속 못 본 이관 문서 → 후보(키셋 묶음)
CREATE INDEX idx_migration_item_missing ON migration_item (job_id, missing_streak, id) WHERE status = 'COMPLETED';
-- 64 #12 관리 항목 표의 단계 필터(키셋 id > after)
CREATE INDEX idx_migration_item_stage ON migration_item (job_id, stage, id);

-- 델타 후보: 상태별 키셋은 V7의 (job_id, status, item_id)가 맡는다. 대조에서 휴지통 보낸 문서 제외용만 더한다.
CREATE INDEX idx_migration_delete_candidate_trashed ON migration_delete_candidate (job_id, target_page_id)
    WHERE status = 'TRASHED';

-- 63 P2 / 64 #9 대조 lease: 도는 노드가 죽으면 RUNNING이 영영 남던 것 — 토큰·하트비트로 넘겨받는다
ALTER TABLE migration_reconciliation ADD COLUMN run_token VARCHAR(64);
ALTER TABLE migration_reconciliation ADD COLUMN heartbeat_at TIMESTAMPTZ;

-- 64 #8 산출물 바이트: 정비 루프가 10분마다 migration_payload 전체를 sum 하던 것 대신 샤드 카운터.
-- 잡마다 16칸(item_id % 16)으로 나눠 동시 쓰기가 한 행에 몰리지 않게 한다. FK를 두지 않는다 — 잡 삭제가 산출물을
-- cascade로 지우며 이 트리거가 같은 잡 칸을 고치기 때문이다(정비 루프가 잡 없는 칸을 치운다).
CREATE TABLE migration_payload_usage (
    job_id  BIGINT   NOT NULL,
    shard   SMALLINT NOT NULL,
    bytes   BIGINT   NOT NULL DEFAULT 0,
    PRIMARY KEY (job_id, shard)
);

CREATE FUNCTION migration_payload_usage_trigger() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    delta BIGINT := 0;
    target_job BIGINT;
    target_item BIGINT;
BEGIN
    IF TG_OP IN ('INSERT', 'UPDATE') AND NEW.storage_ref IS NOT NULL THEN
        delta := delta + NEW.size_bytes;
    END IF;
    IF TG_OP IN ('UPDATE', 'DELETE') AND OLD.storage_ref IS NOT NULL THEN
        delta := delta - OLD.size_bytes;
    END IF;
    IF delta = 0 THEN
        RETURN NULL;
    END IF;
    IF TG_OP = 'DELETE' THEN
        target_job := OLD.job_id;
        target_item := OLD.item_id;
    ELSE
        target_job := NEW.job_id;
        target_item := NEW.item_id;
    END IF;
    INSERT INTO migration_payload_usage (job_id, shard, bytes)
    VALUES (target_job, (target_item % 16)::smallint, delta)
    ON CONFLICT (job_id, shard) DO UPDATE SET bytes = migration_payload_usage.bytes + EXCLUDED.bytes;
    RETURN NULL;
END;
$$;

CREATE TRIGGER trg_migration_payload_usage
    AFTER INSERT OR UPDATE OF size_bytes, storage_ref OR DELETE ON migration_payload
    FOR EACH ROW EXECUTE FUNCTION migration_payload_usage_trigger();

INSERT INTO migration_payload_usage (job_id, shard, bytes)
SELECT job_id, (item_id % 16)::smallint, sum(size_bytes)
  FROM migration_payload
 WHERE storage_ref IS NOT NULL
 GROUP BY job_id, (item_id % 16);
