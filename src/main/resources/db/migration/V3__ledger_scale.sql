-- WIKI-2 W1 — 원장 스케일(2TB+). 10_planner_spec §C-2·C-5·C-8, 15_scale_audit S-09~S-21·S-29~S-31.
--
-- 바뀌는 것 한눈에:
--   1. migration_item·migration_issue를 job_id LIST 파티션 테이블로 다시 만든다(PK (job_id, id)).
--      잡이 끝나면 파티션째 DROP한다 — 수천만 행 DELETE의 WAL·VACUUM을 피하는 것이 목적이다(D-04).
--      파티션은 잡 INSERT 트리거가 만든다. 어느 경로(서비스·테스트·수동 SQL)로 잡을 만들어도
--      파티션이 빠지지 않는다. DEFAULT 파티션은 두지 않는다 — 파티션이 없는 잡의 행은 거부돼야 한다.
--   2. 대기 시각은 ready_at 한 컬럼(재시도·부모 대기·속도 제한 대기 공통). NOT NULL이고, "바로 집어도 된다"는
--      epoch다. claim은 부분 인덱스 (job_id, lane, ready_at, id)를 그대로 탄다.
--   3. 진행 집계는 migration_job_counter — 항목·blob 테이블의 **문장 단위 트리거**가 상태 전이와 같은
--      트랜잭션에서 증감한다. 상태 API·잡 마감은 이것만 읽는다(GROUP BY 풀 스캔 금지, S-13·S-14).
--   4. 첨부 바이트 원장(migration_blob·migration_blob_part)과 아카이브 색인(migration_archive_object)도
--      같은 파티션 규칙으로 미리 만든다(W2·W4가 채운다).
--   5. 발견 체크포인트·노드 하트비트·원본 속도 제한 상태·진행 스냅샷·이슈 집계·스페이스 매핑.
--   6. migration_payload는 본문을 파일 저장소로 옮기고 ref만 둔다(옛 행의 inline body는 그대로 읽힌다).
--
-- 기존 데이터는 dev 잡뿐이다(이관 모듈은 09-06부터 보류 상태로 배포돼 있었다). 그래도 버리지 않고
-- 임시 테이블로 옮겨 새 파티션에 다시 넣는다. id 시퀀스는 그대로 이어 쓴다.

-- ---------------------------------------------------------------------------------------------
-- 0. 공급자·잡 상태 확장
-- ---------------------------------------------------------------------------------------------
-- NOTION은 노션 **API** 공급자다(이름은 호환 때문에 유지 — object map의 source_key 해시에 공급자 이름이
-- 들어가 있어 바꾸면 옛 매핑과 갈라진다). 새로 둘: 컨플 XML 백업 아카이브, 노션 내보내기 zip.
ALTER TABLE migration_job DROP CONSTRAINT chk_migration_job_provider;
ALTER TABLE migration_job ADD CONSTRAINT chk_migration_job_provider
    CHECK (provider IN ('CONFLUENCE_DC', 'CONFLUENCE_ARCHIVE', 'NOTION_EXPORT', 'NOTION'));
ALTER TABLE migration_object_map DROP CONSTRAINT chk_migration_object_provider;
ALTER TABLE migration_object_map ADD CONSTRAINT chk_migration_object_provider
    CHECK (provider IN ('CONFLUENCE_DC', 'CONFLUENCE_ARCHIVE', 'NOTION_EXPORT', 'NOTION'));

-- PAUSED(관리자 일시정지)·COMPLETED_WITH_WARNINGS(W5에서 쓴다)를 더한다. 이름이 길어 폭을 넓힌다.
ALTER TABLE migration_job ALTER COLUMN status TYPE VARCHAR(32);
ALTER TABLE migration_job DROP CONSTRAINT chk_migration_job_status;
ALTER TABLE migration_job ADD CONSTRAINT chk_migration_job_status
    CHECK (status IN ('PENDING', 'RUNNING', 'PAUSED', 'COMPLETED', 'COMPLETED_WITH_WARNINGS',
                      'FAILED', 'CANCELLED'));
ALTER TABLE migration_job DROP CONSTRAINT chk_migration_job_timestamps;
ALTER TABLE migration_job ADD CONSTRAINT chk_migration_job_timestamps
    CHECK ((status = 'PENDING' AND started_at IS NULL AND completed_at IS NULL)
        OR (status IN ('RUNNING', 'PAUSED') AND started_at IS NOT NULL AND completed_at IS NULL)
        OR (status IN ('COMPLETED', 'COMPLETED_WITH_WARNINGS', 'FAILED', 'CANCELLED')
            AND started_at IS NOT NULL AND completed_at IS NOT NULL));

-- 공급자별 비밀이 아닌 설정(아카이브 위치·노션 루트·속도 예산 등)은 JSON 한 칸에 둔다 — 공급자가 늘 때마다
-- 컬럼을 늘리지 않는다. 비밀(토큰·S3 키)은 여기 넣지 않고 migration_source.auth_token(암호문)에 둔다.
ALTER TABLE migration_job ADD COLUMN options_json TEXT;
-- 비동기 발견(S-24): 상태와 노드 lease. 노드가 죽으면 lease가 만료돼 다른 노드가 체크포인트부터 잇는다.
ALTER TABLE migration_job ADD COLUMN discovery_state VARCHAR(16) NOT NULL DEFAULT 'IDLE';
ALTER TABLE migration_job ADD COLUMN discovery_error VARCHAR(128);
ALTER TABLE migration_job ADD COLUMN discovery_owner VARCHAR(64);
ALTER TABLE migration_job ADD COLUMN discovery_lease_expires_at TIMESTAMPTZ;
ALTER TABLE migration_job ADD COLUMN discovery_started_at TIMESTAMPTZ;
ALTER TABLE migration_job ADD COLUMN discovery_finished_at TIMESTAMPTZ;
-- 마크다운 산출물 보존 기한(링크 정리 + 7일, S-09). 지나면 정비 작업이 지운다.
ALTER TABLE migration_job ADD COLUMN payload_purge_after TIMESTAMPTZ;
ALTER TABLE migration_job ADD CONSTRAINT chk_migration_job_discovery
    CHECK (discovery_state IN ('IDLE', 'RUNNING', 'DONE', 'FAILED'));

-- 원본: 아카이브·노션 원본에는 baseUrl·spaceKey가 없다. 토큰은 암호문이고(C-8), 잡이 끝나면 파기한다.
ALTER TABLE migration_source ALTER COLUMN base_url DROP NOT NULL;
ALTER TABLE migration_source ALTER COLUMN space_key DROP NOT NULL;
ALTER TABLE migration_source ALTER COLUMN auth_token DROP NOT NULL;
ALTER TABLE migration_source ADD COLUMN credentials_forgotten_at TIMESTAMPTZ;
-- 공급자별 원본 위치(비밀 아님): 아카이브 {kind: MOUNT|S3, path|uri}, 노션 루트 등. 공급자 어댑터가 해석한다.
ALTER TABLE migration_source ADD COLUMN config_json TEXT;

-- 사이트 단위 이관의 스페이스 매핑(원본 스페이스 → 기존 대상 또는 새로 만들 대상).
CREATE TABLE migration_space_mapping (
    job_id             BIGINT       NOT NULL REFERENCES migration_job (id) ON DELETE CASCADE,
    source_space_key   VARCHAR(255) NOT NULL CHECK (source_space_key <> ''),
    target_space_id    BIGINT,
    create_space_key   VARCHAR(64),
    create_space_name  VARCHAR(255),
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (job_id, source_space_key),
    CONSTRAINT chk_migration_space_mapping_target
        CHECK (target_space_id IS NOT NULL OR create_space_key IS NOT NULL)
);

-- ---------------------------------------------------------------------------------------------
-- 1. 옛 원장을 임시로 비켜 두고 지운다(인덱스·제약 이름을 새 테이블이 그대로 쓰게)
-- ---------------------------------------------------------------------------------------------
CREATE TEMP TABLE v2_item ON COMMIT DROP AS SELECT * FROM migration_item;
CREATE TEMP TABLE v2_issue ON COMMIT DROP AS SELECT * FROM migration_issue;
CREATE TEMP TABLE v2_payload ON COMMIT DROP AS SELECT * FROM migration_payload;

ALTER SEQUENCE migration_item_id_seq OWNED BY NONE;
ALTER SEQUENCE migration_issue_id_seq OWNED BY NONE;
ALTER SEQUENCE migration_payload_id_seq OWNED BY NONE;
DROP TABLE migration_payload;
DROP TABLE migration_issue;
DROP TABLE migration_item;

-- ---------------------------------------------------------------------------------------------
-- 2. 항목(문서 단위) — job_id LIST 파티션
-- ---------------------------------------------------------------------------------------------
-- lane은 stage에서 파생되는 풀 구분이다(META: 추출·정규화, BYTES: 첨부, WRITE: 위키 쓰기·검증).
-- claim 인덱스 앞에 두어 풀마다 자기 몫만 정렬된 채로 읽는다 — stage IN (...)으로 거르면 대기 행
-- 수백만을 매번 정렬하게 된다(S-12).
CREATE TABLE migration_item (
    id                  BIGINT        NOT NULL DEFAULT nextval('migration_item_id_seq'),
    job_id              BIGINT        NOT NULL,
    source_key          VARCHAR(64)   NOT NULL CHECK (source_key ~ '^[a-f0-9]{64}$'),
    external_object_id  VARCHAR(512)  NOT NULL CHECK (external_object_id <> ''),
    source_version      VARCHAR(100),
    source_checksum     VARCHAR(64)   NOT NULL CHECK (source_checksum ~ '^[a-f0-9]{64}$'),
    payload_ref         VARCHAR(1024) NOT NULL CHECK (payload_ref <> ''),
    stage               VARCHAR(16)   NOT NULL,
    status              VARCHAR(16)   NOT NULL,
    lane                VARCHAR(8)    NOT NULL,
    retry_count         INTEGER       NOT NULL DEFAULT 0 CHECK (retry_count >= 0),
    ready_at            TIMESTAMPTZ   NOT NULL DEFAULT 'epoch',
    -- 처음 DEFERRED(부모 대기·속도 제한)에 들어간 시각. 최대 대기를 넘기면 강등 처리한다(S-29).
    deferred_since      TIMESTAMPTZ,
    target_page_id      BIGINT,
    last_error_code     VARCHAR(128),
    dead_lettered_at    TIMESTAMPTZ,
    skip_reason         VARCHAR(512),
    sibling_order       INTEGER,
    -- 원본 부모의 외부 id(발견이 안다면). 형제 순서 패스와 부모 대기 판정이 스냅샷 없이 쓴다.
    parent_external_id  VARCHAR(512),
    claimed_by          VARCHAR(64),
    claim_token         VARCHAR(36),
    lease_expires_at    TIMESTAMPTZ,
    created_at          TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ   NOT NULL DEFAULT now(),
    lock_version        BIGINT        NOT NULL DEFAULT 0,
    CONSTRAINT pk_migration_item PRIMARY KEY (job_id, id),
    CONSTRAINT uk_migration_item_source UNIQUE (job_id, source_key),
    CONSTRAINT fk_migration_item_job FOREIGN KEY (job_id) REFERENCES migration_job (id) ON DELETE CASCADE,
    CONSTRAINT chk_migration_item_stage
        CHECK (stage IN ('EXTRACT', 'NORMALIZE', 'MEDIA_COPY', 'RESOLVE', 'VERIFY', 'DONE')),
    CONSTRAINT chk_migration_item_status
        CHECK (status IN ('PENDING', 'RUNNING', 'RETRY_WAIT', 'DEFERRED', 'COMPLETED', 'DEAD_LETTER',
                          'SKIPPED')),
    CONSTRAINT chk_migration_item_lane CHECK (lane IN ('META', 'BYTES', 'WRITE')),
    CONSTRAINT chk_migration_item_done CHECK ((stage = 'DONE') = (status = 'COMPLETED')),
    CONSTRAINT chk_migration_item_dead_letter
        CHECK ((status = 'DEAD_LETTER') = (dead_lettered_at IS NOT NULL)
            AND (status <> 'DEAD_LETTER' OR last_error_code IS NOT NULL)),
    CONSTRAINT chk_migration_item_skip CHECK ((status = 'SKIPPED') = (skip_reason IS NOT NULL)),
    CONSTRAINT chk_migration_item_lease
        CHECK ((status = 'RUNNING')
            = (claimed_by IS NOT NULL AND claimed_by <> ''
                AND claim_token IS NOT NULL AND claim_token <> ''
                AND lease_expires_at IS NOT NULL))
) PARTITION BY LIST (job_id);
ALTER SEQUENCE migration_item_id_seq OWNED BY migration_item.id;

-- claim: 풀(lane)별로 (ready_at, id) 순서가 인덱스에서 바로 나온다. 집을 수 있는 상태만 담아 작게 유지한다.
CREATE INDEX idx_migration_item_claim ON migration_item (job_id, lane, ready_at, id)
    WHERE status IN ('PENDING', 'RETRY_WAIT', 'DEFERRED');
-- 만료 lease 회수 — RUNNING만 담는 부분 인덱스라 작다.
CREATE INDEX idx_migration_item_lease ON migration_item (lease_expires_at) WHERE status = 'RUNNING';
-- id 단건 조회(JPA findById·페이로드 저장소의 job 확인). PK (job_id, id)는 id만으로 seek하지 못한다.
CREATE INDEX idx_migration_item_id ON migration_item (id);
-- 항목 표 키셋(상태·오류 코드 필터).
CREATE INDEX idx_migration_item_status ON migration_item (job_id, status, id);
CREATE INDEX idx_migration_item_error ON migration_item (job_id, last_error_code, id)
    WHERE last_error_code IS NOT NULL;
CREATE INDEX idx_migration_item_parent ON migration_item (job_id, parent_external_id)
    WHERE parent_external_id IS NOT NULL;

-- ---------------------------------------------------------------------------------------------
-- 3. 이슈(표본 상세) — 파티션. 집계는 migration_issue_counter(아래)
-- ---------------------------------------------------------------------------------------------
CREATE TABLE migration_issue (
    id                BIGINT        NOT NULL DEFAULT nextval('migration_issue_id_seq'),
    job_id            BIGINT        NOT NULL,
    item_id           BIGINT,
    issue_key         VARCHAR(64)   NOT NULL CHECK (issue_key ~ '^[a-f0-9]{64}$'),
    severity          VARCHAR(16)   NOT NULL,
    code              VARCHAR(128)  NOT NULL CHECK (code <> ''),
    source_path       VARCHAR(1024) NOT NULL CHECK (source_path <> ''),
    occurrence_count  INTEGER       NOT NULL DEFAULT 1 CHECK (occurrence_count > 0),
    created_at        TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ   NOT NULL DEFAULT now(),
    lock_version      BIGINT        NOT NULL DEFAULT 0,
    CONSTRAINT pk_migration_issue PRIMARY KEY (job_id, id),
    CONSTRAINT uk_migration_issue_key UNIQUE (job_id, item_id, issue_key),
    CONSTRAINT fk_migration_issue_job FOREIGN KEY (job_id) REFERENCES migration_job (id) ON DELETE CASCADE,
    CONSTRAINT chk_migration_issue_severity CHECK (severity IN ('INFO', 'WARNING', 'ERROR'))
) PARTITION BY LIST (job_id);
ALTER SEQUENCE migration_issue_id_seq OWNED BY migration_issue.id;
-- 잡 단위 손실(item_id NULL)의 중복 방지(V2와 같은 이유 — NULL은 서로 달라 위 UNIQUE가 안 걸린다).
CREATE UNIQUE INDEX uk_migration_issue_job_key ON migration_issue (job_id, issue_key) WHERE item_id IS NULL;
CREATE INDEX idx_migration_issue_job ON migration_issue (job_id, severity, id);
CREATE INDEX idx_migration_issue_code ON migration_issue (job_id, code, id);
CREATE INDEX idx_migration_issue_item ON migration_issue (item_id);

-- ---------------------------------------------------------------------------------------------
-- 4. 첨부 바이트 원장 — 파티션(W2가 채운다). 페이지 항목 하나에 blob 여럿.
-- ---------------------------------------------------------------------------------------------
CREATE SEQUENCE migration_blob_id_seq;
CREATE TABLE migration_blob (
    id                    BIGINT        NOT NULL DEFAULT nextval('migration_blob_id_seq'),
    job_id                BIGINT        NOT NULL,
    item_id               BIGINT        NOT NULL,
    source_key            VARCHAR(64)   NOT NULL CHECK (source_key ~ '^[a-f0-9]{64}$'),
    -- 공급자가 해석하는 원본 위치(JSON). 노션 파일 URL처럼 만료되는 값은 넣지 않는다(locator만).
    source_locator        TEXT          NOT NULL CHECK (source_locator <> ''),
    filename              VARCHAR(1024) NOT NULL CHECK (filename <> ''),
    media_type            VARCHAR(255),
    declared_size         BIGINT        CHECK (declared_size >= 0),
    declared_sha256       VARCHAR(64)   CHECK (declared_sha256 ~ '^[a-f0-9]{64}$'),
    source_version        VARCHAR(100),
    transferred_bytes     BIGINT        NOT NULL DEFAULT 0 CHECK (transferred_bytes >= 0),
    actual_sha256         VARCHAR(64)   CHECK (actual_sha256 ~ '^[a-f0-9]{64}$'),
    upload_session_id     VARCHAR(128),
    target_attachment_id  BIGINT,
    stage                 VARCHAR(16)   NOT NULL,
    status                VARCHAR(16)   NOT NULL,
    lane                  VARCHAR(8)    NOT NULL DEFAULT 'BYTES',
    retry_count           INTEGER       NOT NULL DEFAULT 0 CHECK (retry_count >= 0),
    ready_at              TIMESTAMPTZ   NOT NULL DEFAULT 'epoch',
    deferred_since        TIMESTAMPTZ,
    last_error_code       VARCHAR(128),
    dead_lettered_at      TIMESTAMPTZ,
    skip_reason           VARCHAR(512),
    claimed_by            VARCHAR(64),
    claim_token           VARCHAR(36),
    lease_expires_at      TIMESTAMPTZ,
    created_at            TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at            TIMESTAMPTZ   NOT NULL DEFAULT now(),
    lock_version          BIGINT        NOT NULL DEFAULT 0,
    CONSTRAINT pk_migration_blob PRIMARY KEY (job_id, id),
    CONSTRAINT uk_migration_blob_source UNIQUE (job_id, source_key),
    CONSTRAINT fk_migration_blob_job FOREIGN KEY (job_id) REFERENCES migration_job (id) ON DELETE CASCADE,
    CONSTRAINT chk_migration_blob_stage CHECK (stage IN ('TRANSFER', 'DONE')),
    CONSTRAINT chk_migration_blob_status
        CHECK (status IN ('PENDING', 'RUNNING', 'RETRY_WAIT', 'DEFERRED', 'COMPLETED', 'DEAD_LETTER',
                          'SKIPPED')),
    CONSTRAINT chk_migration_blob_lane CHECK (lane IN ('META', 'BYTES', 'WRITE')),
    CONSTRAINT chk_migration_blob_done CHECK ((stage = 'DONE') = (status = 'COMPLETED')),
    CONSTRAINT chk_migration_blob_dead_letter
        CHECK ((status = 'DEAD_LETTER') = (dead_lettered_at IS NOT NULL)
            AND (status <> 'DEAD_LETTER' OR last_error_code IS NOT NULL)),
    CONSTRAINT chk_migration_blob_skip CHECK ((status = 'SKIPPED') = (skip_reason IS NOT NULL)),
    CONSTRAINT chk_migration_blob_lease
        CHECK ((status = 'RUNNING')
            = (claimed_by IS NOT NULL AND claimed_by <> ''
                AND claim_token IS NOT NULL AND claim_token <> ''
                AND lease_expires_at IS NOT NULL))
) PARTITION BY LIST (job_id);
ALTER SEQUENCE migration_blob_id_seq OWNED BY migration_blob.id;
CREATE INDEX idx_migration_blob_claim ON migration_blob (job_id, lane, ready_at, id)
    WHERE status IN ('PENDING', 'RETRY_WAIT', 'DEFERRED');
CREATE INDEX idx_migration_blob_lease ON migration_blob (lease_expires_at) WHERE status = 'RUNNING';
CREATE INDEX idx_migration_blob_item ON migration_blob (job_id, item_id, id);
CREATE INDEX idx_migration_blob_id ON migration_blob (id);
CREATE INDEX idx_migration_blob_status ON migration_blob (job_id, status, id);

-- 파트 원장(presigned·proxy 공통). ETag는 전체 무결성 해시로 쓰지 않는다(sha256 별도).
CREATE TABLE migration_blob_part (
    job_id       BIGINT       NOT NULL,
    blob_id      BIGINT       NOT NULL,
    part_number  INTEGER      NOT NULL CHECK (part_number >= 1 AND part_number <= 10000),
    byte_offset  BIGINT       NOT NULL CHECK (byte_offset >= 0),
    byte_length  BIGINT       NOT NULL CHECK (byte_length > 0),
    etag         VARCHAR(256),
    sha256       VARCHAR(64)  CHECK (sha256 ~ '^[a-f0-9]{64}$'),
    status       VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    uploaded_at  TIMESTAMPTZ,
    CONSTRAINT pk_migration_blob_part PRIMARY KEY (job_id, blob_id, part_number),
    CONSTRAINT fk_migration_blob_part_job FOREIGN KEY (job_id) REFERENCES migration_job (id) ON DELETE CASCADE,
    CONSTRAINT chk_migration_blob_part_status CHECK (status IN ('PENDING', 'UPLOADED')),
    CONSTRAINT chk_migration_blob_part_uploaded CHECK ((status = 'UPLOADED') = (uploaded_at IS NOT NULL))
) PARTITION BY LIST (job_id);

-- ---------------------------------------------------------------------------------------------
-- 5. 아카이브 색인(W4) — entities.xml 객체의 세그먼트 파일 위치. 파티션.
-- ---------------------------------------------------------------------------------------------
CREATE TABLE migration_archive_object (
    job_id        BIGINT       NOT NULL,
    object_class  VARCHAR(64)  NOT NULL,
    object_id     VARCHAR(128) NOT NULL,
    -- 소속(본문의 콘텐츠·첨부의 페이지·댓글의 페이지 등). 조립할 때 이 값으로 모은다.
    ref_id        VARCHAR(128),
    segment       INTEGER      NOT NULL CHECK (segment >= 0),
    byte_offset   BIGINT       NOT NULL CHECK (byte_offset >= 0),
    byte_length   INTEGER      NOT NULL CHECK (byte_length > 0),
    CONSTRAINT pk_migration_archive_object PRIMARY KEY (job_id, object_class, object_id),
    CONSTRAINT fk_migration_archive_object_job FOREIGN KEY (job_id) REFERENCES migration_job (id)
        ON DELETE CASCADE
) PARTITION BY LIST (job_id);
CREATE INDEX idx_migration_archive_object_ref ON migration_archive_object (job_id, ref_id, object_class);

-- ---------------------------------------------------------------------------------------------
-- 6. 파티션 관리 — 잡 INSERT 때 만들고, 잡 삭제·테스트 정리 때 통째로 버린다
-- ---------------------------------------------------------------------------------------------
-- CREATE TABLE ... PARTITION OF는 부모에 ACCESS EXCLUSIVE를 잡아 진행 중인 claim을 전부 세운다.
-- 대신 LIKE로 빈 테이블을 만든 뒤 ATTACH(부모에는 SHARE UPDATE EXCLUSIVE — DML과 공존)한다.
-- 빈 테이블이라 ATTACH의 검증 스캔·인덱스 생성은 즉시 끝난다.
CREATE FUNCTION migration_ensure_job_partitions(p_job BIGINT) RETURNS void
    LANGUAGE plpgsql AS $$
DECLARE
    parent TEXT;
    child  TEXT;
BEGIN
    FOREACH parent IN ARRAY ARRAY['migration_item', 'migration_issue', 'migration_blob',
                                  'migration_blob_part', 'migration_archive_object'] LOOP
        child := parent || '_p' || p_job;
        IF to_regclass(child) IS NULL THEN
            EXECUTE format('CREATE TABLE %I (LIKE %I INCLUDING DEFAULTS INCLUDING CONSTRAINTS)',
                           child, parent);
            -- 상태 전이가 잦은 두 테이블은 HOT 갱신 여지를 둔다(fillfactor 80).
            IF parent IN ('migration_item', 'migration_blob') THEN
                EXECUTE format('ALTER TABLE %I SET (fillfactor = 80)', child);
            END IF;
            EXECUTE format('ALTER TABLE %I ATTACH PARTITION %I FOR VALUES IN (%s)', parent, child, p_job);
        END IF;
    END LOOP;
END;
$$;

CREATE FUNCTION migration_drop_job_partitions(p_job BIGINT) RETURNS void
    LANGUAGE plpgsql AS $$
DECLARE
    parent TEXT;
BEGIN
    FOREACH parent IN ARRAY ARRAY['migration_blob_part', 'migration_blob', 'migration_issue',
                                  'migration_archive_object', 'migration_item'] LOOP
        EXECUTE format('DROP TABLE IF EXISTS %I', parent || '_p' || p_job);
    END LOOP;
END;
$$;

CREATE FUNCTION migration_job_partitions_trigger() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    PERFORM migration_ensure_job_partitions(NEW.id);
    RETURN NULL;
END;
$$;
CREATE TRIGGER trg_migration_job_partitions
    AFTER INSERT ON migration_job
    FOR EACH ROW EXECUTE FUNCTION migration_job_partitions_trigger();

-- 이미 있는 잡의 파티션.
SELECT migration_ensure_job_partitions(id) FROM migration_job;

-- ---------------------------------------------------------------------------------------------
-- 7. 진행 집계 — 상태 전이와 같은 트랜잭션(문장 단위 트리거)
-- ---------------------------------------------------------------------------------------------
-- shard는 커넥션(백엔드 pid % 32)으로 나눈다. 동시 워커 수십 개가 한 행을 두고 줄 서지 않게 하는 최소 장치다.
-- 읽을 때는 shard를 합친다. 한 shard 행의 n은 음수가 될 수 있다(다른 커넥션이 넣은 것을 이 커넥션이 뺐을 때).
CREATE TABLE migration_job_counter (
    job_id  BIGINT      NOT NULL REFERENCES migration_job (id) ON DELETE CASCADE,
    kind    VARCHAR(8)  NOT NULL,
    stage   VARCHAR(16) NOT NULL,
    status  VARCHAR(16) NOT NULL,
    shard   SMALLINT    NOT NULL,
    n       BIGINT      NOT NULL DEFAULT 0,
    bytes   BIGINT      NOT NULL DEFAULT 0,
    PRIMARY KEY (job_id, kind, stage, status, shard),
    CONSTRAINT chk_migration_job_counter_kind CHECK (kind IN ('PAGE', 'BLOB'))
);

CREATE FUNCTION migration_counter_apply(p_kind TEXT, p_deltas JSONB) RETURNS void
    LANGUAGE plpgsql AS $$
BEGIN
    -- 키 순서로 정렬해 넣는다 — 한 트랜잭션이 여러 행을 건드릴 때 잠금 순서를 고정해 교착을 막는다.
    INSERT INTO migration_job_counter AS c (job_id, kind, stage, status, shard, n, bytes)
    SELECT (d->>'job_id')::BIGINT, p_kind, d->>'stage', d->>'status',
           (pg_backend_pid() % 32)::SMALLINT, (d->>'n')::BIGINT, (d->>'bytes')::BIGINT
      FROM jsonb_array_elements(p_deltas) d
     ORDER BY 1, 3, 4
    ON CONFLICT (job_id, kind, stage, status, shard)
        DO UPDATE SET n = c.n + EXCLUDED.n, bytes = c.bytes + EXCLUDED.bytes;
END;
$$;

-- 삭제는 남아 있는 집계 행만 줄인다. 잡 삭제 cascade 중에는 잡 행이 이미 없어 INSERT하면 FK에 걸리고,
-- 집계 행 자체도 같은 cascade로 지워진다.
CREATE FUNCTION migration_counter_subtract(p_kind TEXT, p_deltas JSONB) RETURNS void
    LANGUAGE plpgsql AS $$
BEGIN
    UPDATE migration_job_counter c
       SET n = c.n + (d->>'n')::BIGINT, bytes = c.bytes + (d->>'bytes')::BIGINT
      FROM jsonb_array_elements(p_deltas) d
     WHERE c.job_id = (d->>'job_id')::BIGINT AND c.kind = p_kind AND c.stage = d->>'stage'
       AND c.status = d->>'status' AND c.shard = (pg_backend_pid() % 32)::SMALLINT
       AND EXISTS (SELECT 1 FROM migration_job j WHERE j.id = c.job_id);
    -- 이 shard에 행이 없었으면(다른 커넥션이 넣은 행을 지움) 새 행으로 음수를 남긴다 — 잡이 살아 있을 때만.
    INSERT INTO migration_job_counter AS c (job_id, kind, stage, status, shard, n, bytes)
    SELECT (d->>'job_id')::BIGINT, p_kind, d->>'stage', d->>'status',
           (pg_backend_pid() % 32)::SMALLINT, (d->>'n')::BIGINT, (d->>'bytes')::BIGINT
      FROM jsonb_array_elements(p_deltas) d
     WHERE EXISTS (SELECT 1 FROM migration_job j WHERE j.id = (d->>'job_id')::BIGINT)
     ORDER BY 1, 3, 4
    ON CONFLICT (job_id, kind, stage, status, shard) DO NOTHING;
END;
$$;

CREATE FUNCTION migration_item_counter_trigger() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    deltas JSONB;
BEGIN
    IF TG_OP = 'INSERT' THEN
        SELECT jsonb_agg(jsonb_build_object('job_id', job_id, 'stage', stage, 'status', status,
                                            'n', cnt, 'bytes', 0))
          INTO deltas
          FROM (SELECT job_id, stage, status, count(*) AS cnt FROM new_rows
                 GROUP BY job_id, stage, status) g;
    ELSIF TG_OP = 'DELETE' THEN
        SELECT jsonb_agg(jsonb_build_object('job_id', job_id, 'stage', stage, 'status', status,
                                            'n', -cnt, 'bytes', 0))
          INTO deltas
          FROM (SELECT job_id, stage, status, count(*) AS cnt FROM old_rows
                 GROUP BY job_id, stage, status) g;
    ELSE
        -- 하트비트처럼 상태가 안 바뀐 UPDATE는 순변화가 0이라 아무것도 쓰지 않는다.
        SELECT jsonb_agg(jsonb_build_object('job_id', job_id, 'stage', stage, 'status', status,
                                            'n', cnt, 'bytes', 0))
          INTO deltas
          FROM (SELECT job_id, stage, status, sum(d) AS cnt
                  FROM (SELECT job_id, stage, status, 1 AS d FROM new_rows
                        UNION ALL
                        SELECT job_id, stage, status, -1 AS d FROM old_rows) u
                 GROUP BY job_id, stage, status
                HAVING sum(d) <> 0) g;
    END IF;
    IF deltas IS NOT NULL AND TG_OP = 'DELETE' THEN
        PERFORM migration_counter_subtract('PAGE', deltas);
    ELSIF deltas IS NOT NULL THEN
        PERFORM migration_counter_apply('PAGE', deltas);
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER trg_migration_item_counter_ins AFTER INSERT ON migration_item
    REFERENCING NEW TABLE AS new_rows FOR EACH STATEMENT EXECUTE FUNCTION migration_item_counter_trigger();
CREATE TRIGGER trg_migration_item_counter_upd AFTER UPDATE ON migration_item
    REFERENCING OLD TABLE AS old_rows NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION migration_item_counter_trigger();
CREATE TRIGGER trg_migration_item_counter_del AFTER DELETE ON migration_item
    REFERENCING OLD TABLE AS old_rows FOR EACH STATEMENT EXECUTE FUNCTION migration_item_counter_trigger();

CREATE FUNCTION migration_blob_counter_trigger() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    deltas JSONB;
BEGIN
    IF TG_OP = 'INSERT' THEN
        SELECT jsonb_agg(jsonb_build_object('job_id', job_id, 'stage', stage, 'status', status,
                                            'n', cnt, 'bytes', b))
          INTO deltas
          FROM (SELECT job_id, stage, status, count(*) AS cnt, coalesce(sum(declared_size), 0) AS b
                  FROM new_rows GROUP BY job_id, stage, status) g;
    ELSIF TG_OP = 'DELETE' THEN
        SELECT jsonb_agg(jsonb_build_object('job_id', job_id, 'stage', stage, 'status', status,
                                            'n', -cnt, 'bytes', -b))
          INTO deltas
          FROM (SELECT job_id, stage, status, count(*) AS cnt, coalesce(sum(declared_size), 0) AS b
                  FROM old_rows GROUP BY job_id, stage, status) g;
    ELSE
        SELECT jsonb_agg(jsonb_build_object('job_id', job_id, 'stage', stage, 'status', status,
                                            'n', cnt, 'bytes', b))
          INTO deltas
          FROM (SELECT job_id, stage, status, sum(d) AS cnt, sum(sz) AS b
                  FROM (SELECT job_id, stage, status, 1 AS d, coalesce(declared_size, 0) AS sz FROM new_rows
                        UNION ALL
                        SELECT job_id, stage, status, -1 AS d, -coalesce(declared_size, 0) AS sz FROM old_rows) u
                 GROUP BY job_id, stage, status
                HAVING sum(d) <> 0 OR sum(sz) <> 0) g;
    END IF;
    IF deltas IS NOT NULL AND TG_OP = 'DELETE' THEN
        PERFORM migration_counter_subtract('BLOB', deltas);
    ELSIF deltas IS NOT NULL THEN
        PERFORM migration_counter_apply('BLOB', deltas);
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER trg_migration_blob_counter_ins AFTER INSERT ON migration_blob
    REFERENCING NEW TABLE AS new_rows FOR EACH STATEMENT EXECUTE FUNCTION migration_blob_counter_trigger();
CREATE TRIGGER trg_migration_blob_counter_upd AFTER UPDATE ON migration_blob
    REFERENCING OLD TABLE AS old_rows NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION migration_blob_counter_trigger();
CREATE TRIGGER trg_migration_blob_counter_del AFTER DELETE ON migration_blob
    REFERENCING OLD TABLE AS old_rows FOR EACH STATEMENT EXECUTE FUNCTION migration_blob_counter_trigger();

-- 이슈 집계. rows·occurrences는 표본 상세 행의 합(트리거), overflow는 표본 상한(코드당 기본 1,000)을
-- 넘겨 상세 행 없이 센 발생 수(서비스가 직접 올린다, S-16).
CREATE TABLE migration_issue_counter (
    job_id       BIGINT       NOT NULL REFERENCES migration_job (id) ON DELETE CASCADE,
    severity     VARCHAR(16)  NOT NULL,
    code         VARCHAR(128) NOT NULL,
    rows         BIGINT       NOT NULL DEFAULT 0,
    occurrences  BIGINT       NOT NULL DEFAULT 0,
    overflow     BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (job_id, severity, code)
);


CREATE FUNCTION migration_issue_counter_ins() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO migration_issue_counter AS c (job_id, severity, code, rows, occurrences)
    SELECT job_id, severity, code, count(*), sum(occurrence_count)
      FROM new_rows GROUP BY job_id, severity, code ORDER BY 1, 2, 3
    ON CONFLICT (job_id, severity, code)
        DO UPDATE SET rows = c.rows + EXCLUDED.rows, occurrences = c.occurrences + EXCLUDED.occurrences;
    RETURN NULL;
END;
$$;
CREATE FUNCTION migration_issue_counter_upd() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO migration_issue_counter AS c (job_id, severity, code, rows, occurrences)
    SELECT job_id, severity, code, sum(r), sum(o)
      FROM (SELECT job_id, severity, code, 1 AS r, occurrence_count AS o FROM new_rows
            UNION ALL
            SELECT job_id, severity, code, -1, -occurrence_count FROM old_rows) u
     GROUP BY job_id, severity, code
    HAVING sum(r) <> 0 OR sum(o) <> 0
     ORDER BY 1, 2, 3
    ON CONFLICT (job_id, severity, code)
        DO UPDATE SET rows = c.rows + EXCLUDED.rows, occurrences = c.occurrences + EXCLUDED.occurrences;
    RETURN NULL;
END;
$$;
CREATE FUNCTION migration_issue_counter_del() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    -- 잡 삭제 cascade 중에는 집계 행도 같은 cascade로 사라진다. FK 위반을 피하려고 잡이 남은 행만 갱신한다.
    UPDATE migration_issue_counter c
       SET rows = c.rows - g.cnt, occurrences = c.occurrences - g.occ
      FROM (SELECT job_id, severity, code, count(*) AS cnt, sum(occurrence_count) AS occ
              FROM old_rows GROUP BY job_id, severity, code) g
     WHERE c.job_id = g.job_id AND c.severity = g.severity AND c.code = g.code;
    RETURN NULL;
END;
$$;
CREATE TRIGGER trg_migration_issue_counter_ins AFTER INSERT ON migration_issue
    REFERENCING NEW TABLE AS new_rows FOR EACH STATEMENT EXECUTE FUNCTION migration_issue_counter_ins();
CREATE TRIGGER trg_migration_issue_counter_upd AFTER UPDATE ON migration_issue
    REFERENCING OLD TABLE AS old_rows NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION migration_issue_counter_upd();
CREATE TRIGGER trg_migration_issue_counter_del AFTER DELETE ON migration_issue
    REFERENCING OLD TABLE AS old_rows FOR EACH STATEMENT EXECUTE FUNCTION migration_issue_counter_del();

-- 진행 스냅샷(1분). 상태 API의 처리율·ETA 근거. 오래된 것은 정비 작업이 지운다.
CREATE TABLE migration_job_progress (
    job_id             BIGINT           NOT NULL REFERENCES migration_job (id) ON DELETE CASCADE,
    sampled_at         TIMESTAMPTZ      NOT NULL,
    items_done         BIGINT           NOT NULL,
    items_total        BIGINT           NOT NULL,
    bytes_done         BIGINT           NOT NULL,
    bytes_total        BIGINT           NOT NULL,
    items_rate_short   DOUBLE PRECISION NOT NULL,
    items_rate_long    DOUBLE PRECISION NOT NULL,
    bytes_rate_short   DOUBLE PRECISION NOT NULL,
    bytes_rate_long    DOUBLE PRECISION NOT NULL,
    PRIMARY KEY (job_id, sampled_at)
);

-- ---------------------------------------------------------------------------------------------
-- 8. 발견 체크포인트·노드·속도 제한
-- ---------------------------------------------------------------------------------------------
-- cursor_key는 공급자가 정하는 순회 축(DC: page·blogpost, 아카이브: entities 등), cursor는 불투명 문자열.
CREATE TABLE migration_discovery_checkpoint (
    job_id       BIGINT       NOT NULL REFERENCES migration_job (id) ON DELETE CASCADE,
    cursor_key   VARCHAR(64)  NOT NULL CHECK (cursor_key <> ''),
    cursor       TEXT,
    done         BOOLEAN      NOT NULL DEFAULT false,
    discovered   BIGINT       NOT NULL DEFAULT 0,
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (job_id, cursor_key)
);

-- 살아 있는 엔진 노드. 원본 예산을 노드 수로 나눌 때 쓴다(D-06).
CREATE TABLE migration_node (
    worker_id     VARCHAR(64)  PRIMARY KEY,
    started_at    TIMESTAMPTZ  NOT NULL,
    heartbeat_at  TIMESTAMPTZ  NOT NULL
);

-- 원본별 공유 속도 제한 상태. paused_until은 429/503의 Retry-After, rate_factor는 AIMD 계수.
CREATE TABLE migration_source_throttle (
    source_ref    VARCHAR(255)     PRIMARY KEY,
    paused_until  TIMESTAMPTZ,
    rate_factor   DOUBLE PRECISION NOT NULL DEFAULT 1.0 CHECK (rate_factor > 0 AND rate_factor <= 1),
    last_status   INTEGER,
    -- 관리자가 정한 원본 예산(초당 요청). NULL이면 공급자 기본값(DC 20, 노션 2.5).
    budget_rps    DOUBLE PRECISION CHECK (budget_rps IS NULL OR budget_rps > 0),
    updated_at    TIMESTAMPTZ      NOT NULL DEFAULT now()
);

-- ---------------------------------------------------------------------------------------------
-- 9. 산출물 — 본문은 파일 저장소(gzip), DB는 ref·크기·해시만(S-09)
-- ---------------------------------------------------------------------------------------------
-- body는 옛 행(인라인)만 쓴다. 새 행은 storage_ref. job_id는 트리거가 항목에서 채운다(잡 삭제 cascade용).
CREATE TABLE migration_payload (
    id           BIGINT        NOT NULL DEFAULT nextval('migration_payload_id_seq') PRIMARY KEY,
    job_id       BIGINT        NOT NULL REFERENCES migration_job (id) ON DELETE CASCADE,
    item_id      BIGINT        NOT NULL,
    kind         VARCHAR(16)   NOT NULL,
    body         TEXT,
    storage_ref  VARCHAR(1024),
    size_bytes   BIGINT        NOT NULL DEFAULT 0 CHECK (size_bytes >= 0),
    checksum     VARCHAR(64)   NOT NULL CHECK (checksum ~ '^[a-f0-9]{64}$'),
    created_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT uk_migration_payload UNIQUE (item_id, kind),
    CONSTRAINT chk_migration_payload_kind
        CHECK (kind IN ('SNAPSHOT', 'IR', 'MARKDOWN', 'MEDIA_MANIFEST', 'COMMENTS', 'HISTORY')),
    CONSTRAINT chk_migration_payload_location CHECK ((body IS NULL) <> (storage_ref IS NULL))
);
ALTER SEQUENCE migration_payload_id_seq OWNED BY migration_payload.id;
CREATE INDEX idx_migration_payload_job ON migration_payload (job_id, kind);

CREATE FUNCTION migration_payload_job_trigger() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.job_id IS NULL THEN
        SELECT i.job_id INTO NEW.job_id FROM migration_item i WHERE i.id = NEW.item_id;
        IF NEW.job_id IS NULL THEN
            RAISE EXCEPTION 'migration_payload.item_id % has no migration_item', NEW.item_id
                USING ERRCODE = 'foreign_key_violation';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_migration_payload_job BEFORE INSERT ON migration_payload
    FOR EACH ROW EXECUTE FUNCTION migration_payload_job_trigger();

-- 항목을 지우면 그 산출물 행도 지운다(예전 item_id FK cascade를 대신한다 — id만으로는 FK를 걸 수 없다).
CREATE FUNCTION migration_item_payload_cleanup() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM migration_payload p USING old_rows o WHERE p.item_id = o.id AND p.job_id = o.job_id;
    RETURN NULL;
END;
$$;
CREATE TRIGGER trg_migration_item_payload_cleanup AFTER DELETE ON migration_item
    REFERENCING OLD TABLE AS old_rows FOR EACH STATEMENT EXECUTE FUNCTION migration_item_payload_cleanup();

-- 링크 정리·델타가 잡 단위로 훑는 범위(S-17).
CREATE INDEX idx_migration_object_map_last_job ON migration_object_map (last_job_id, id);

-- ---------------------------------------------------------------------------------------------
-- 10. 옛 데이터 복원
-- ---------------------------------------------------------------------------------------------
INSERT INTO migration_item (id, job_id, source_key, external_object_id, source_version, source_checksum,
                            payload_ref, stage, status, lane, retry_count, ready_at, target_page_id,
                            last_error_code, dead_lettered_at, sibling_order, claimed_by, claim_token,
                            lease_expires_at, created_at, updated_at, lock_version)
SELECT id, job_id, source_key, external_object_id, source_version, source_checksum, payload_ref, stage,
       status,
       CASE WHEN stage IN ('EXTRACT', 'NORMALIZE') THEN 'META'
            WHEN stage = 'MEDIA_COPY' THEN 'BYTES' ELSE 'WRITE' END,
       retry_count, coalesce(next_attempt_at, 'epoch'), target_page_id, last_error_code, dead_lettered_at,
       sibling_order, claimed_by, claim_token, lease_expires_at, created_at, updated_at, lock_version
  FROM v2_item;

INSERT INTO migration_issue (id, job_id, item_id, issue_key, severity, code, source_path, occurrence_count,
                             created_at, updated_at, lock_version)
SELECT id, job_id, item_id, issue_key, severity, code, source_path, occurrence_count, created_at, updated_at,
       lock_version
  FROM v2_issue;

INSERT INTO migration_payload (id, job_id, item_id, kind, body, size_bytes, checksum, created_at)
SELECT p.id, i.job_id, p.item_id, p.kind, p.body, octet_length(p.body), p.checksum, p.created_at
  FROM v2_payload p JOIN v2_item i ON i.id = p.item_id;
