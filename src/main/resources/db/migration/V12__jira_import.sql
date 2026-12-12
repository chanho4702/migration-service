-- Jira(Cloud·Data Center) → ALM 이관. 위키 이관 원장(migration_job 계열)과 따로 둔다 —
-- 그쪽은 대상 스페이스·페이지를 전제로 한 파티션 원장이라 이슈·댓글·첨부·링크를 억지로 넣으면 서로 흔들린다.
-- 새 테이블만 만든다(기존 테이블 변경 없음) — 롤백은 이미지만 되돌리면 된다.

CREATE TABLE jira_import_job (
    id                  BIGSERIAL     PRIMARY KEY,
    name                VARCHAR(200)  NOT NULL,
    status              VARCHAR(32)   NOT NULL,
    phase               VARCHAR(16)   NOT NULL,
    source_kind         VARCHAR(8)    NOT NULL,
    base_url            VARCHAR(512)  NOT NULL,
    email               VARCHAR(320),
    auth_token          TEXT,
    project_key         VARCHAR(64)   NOT NULL,
    source_project_id   VARCHAR(64)   NOT NULL,
    source_project_name VARCHAR(255)  NOT NULL,
    -- 원본이 알려 준 이슈 수. 클라우드는 어림수다
    source_total        BIGINT,
    target_project_id   BIGINT,
    target_project_key  VARCHAR(32),
    target_project_name VARCHAR(255),
    include_comments    BOOLEAN       NOT NULL DEFAULT TRUE,
    include_attachments BOOLEAN       NOT NULL DEFAULT TRUE,
    include_worklogs    BOOLEAN       NOT NULL DEFAULT TRUE,
    include_watchers    BOOLEAN       NOT NULL DEFAULT TRUE,
    include_secured     BOOLEAN       NOT NULL DEFAULT FALSE,
    skip_conflicts      BOOLEAN       NOT NULL DEFAULT FALSE,
    scan_cursor         TEXT,
    scan_jql            TEXT,
    scan_started_at     TIMESTAMPTZ,
    run_no              INTEGER       NOT NULL DEFAULT 0,
    run_mode            VARCHAR(16),
    run_started_at      TIMESTAMPTZ,
    run_by              BIGINT,
    -- 원본 목록을 마지막으로 끝까지 읽은 훑기의 시작 시각. 변경분 검색의 기준이다
    synced_at           TIMESTAMPTZ,
    target_stats        TEXT,
    error_code          VARCHAR(128),
    attempts            INTEGER       NOT NULL DEFAULT 0,
    ready_at            TIMESTAMPTZ   NOT NULL,
    lease_token         UUID,
    lease_until         TIMESTAMPTZ,
    created_by          BIGINT        NOT NULL,
    created_at          TIMESTAMPTZ   NOT NULL,
    updated_at          TIMESTAMPTZ   NOT NULL,
    finished_at         TIMESTAMPTZ,
    CONSTRAINT chk_jira_import_job_status CHECK (status IN
        ('ANALYZING', 'READY', 'RUNNING', 'PAUSED', 'COMPLETED', 'COMPLETED_WITH_WARNINGS', 'FAILED', 'CANCELLED')),
    CONSTRAINT chk_jira_import_job_phase CHECK (phase IN ('ANALYZE', 'SCAN', 'ISSUES', 'RELATIONS', 'VERIFY', 'DONE')),
    CONSTRAINT chk_jira_import_job_kind CHECK (source_kind IN ('CLOUD', 'DC'))
);
CREATE INDEX idx_jira_import_job_due ON jira_import_job (ready_at) WHERE status IN ('ANALYZING', 'RUNNING');
-- 한 프로젝트로 두 작업이 동시에 쓰지 않는다
CREATE UNIQUE INDEX uq_jira_import_job_target ON jira_import_job (target_project_id) WHERE status = 'RUNNING';

-- 이슈 하나가 일감 하나. 중단 지점은 남기지 않는다 — 처음부터 다시 해도 ALM의 외부 id 매핑이 중복을 막는다.
CREATE TABLE jira_import_issue (
    id                 BIGSERIAL     PRIMARY KEY,
    job_id             BIGINT        NOT NULL REFERENCES jira_import_job (id) ON DELETE CASCADE,
    source_id          VARCHAR(64)   NOT NULL,
    source_key         VARCHAR(128)  NOT NULL,
    number             BIGINT        NOT NULL,
    title              VARCHAR(300)  NOT NULL,
    source_updated     VARCHAR(64),
    -- 원본 타입·상태의 id. 짝지은 타입이 짝지은 상태를 쓸 수 있는지 실행 전에 본다
    source_type        VARCHAR(255),
    source_status      VARCHAR(255),
    status             VARCHAR(16)   NOT NULL,
    attempts           INTEGER       NOT NULL DEFAULT 0,
    ready_at           TIMESTAMPTZ   NOT NULL,
    claim_token        UUID,
    lease_until        TIMESTAMPTZ,
    target_issue_id    BIGINT,
    target_key         VARCHAR(64),
    error_code         VARCHAR(128),
    -- 원본에 있다고 알려진 수(점검 때)와 실제로 처리한 수
    comments_total     INTEGER       NOT NULL DEFAULT 0,
    comments_done      INTEGER       NOT NULL DEFAULT 0,
    comments_skipped   INTEGER       NOT NULL DEFAULT 0,
    attachments_total  INTEGER       NOT NULL DEFAULT 0,
    attachment_bytes   BIGINT        NOT NULL DEFAULT 0,
    attachment_max     BIGINT        NOT NULL DEFAULT 0,
    attachments_done   INTEGER       NOT NULL DEFAULT 0,
    attachments_failed INTEGER       NOT NULL DEFAULT 0,
    worklogs_total     INTEGER       NOT NULL DEFAULT 0,
    worklogs_done      INTEGER       NOT NULL DEFAULT 0,
    worklogs_skipped   INTEGER       NOT NULL DEFAULT 0,
    updated_at         TIMESTAMPTZ   NOT NULL,
    CONSTRAINT uq_jira_import_issue_source UNIQUE (job_id, source_id),
    CONSTRAINT chk_jira_import_issue_status CHECK (status IN
        ('PENDING', 'RUNNING', 'DONE', 'PARTIAL', 'FAILED', 'SKIPPED'))
);
CREATE INDEX idx_jira_import_issue_due ON jira_import_issue (job_id, number) WHERE status IN ('PENDING', 'RUNNING');
CREATE INDEX idx_jira_import_issue_status ON jira_import_issue (job_id, status, number);
CREATE INDEX idx_jira_import_issue_key ON jira_import_issue (job_id, source_key);

-- 본문·댓글이 가리키지만 아직 옮기지 않은 같은 프로젝트의 이슈. 글에는 원본 주소를 두고, 그 이슈를 나중에 옮기면 이 이슈를
-- 한 번 더 처리해 우리 주소로 바꾼다
CREATE TABLE jira_import_body_link (
    issue_id    BIGINT        NOT NULL REFERENCES jira_import_issue (id) ON DELETE CASCADE,
    job_id      BIGINT        NOT NULL,
    to_key      VARCHAR(128)  NOT NULL,
    PRIMARY KEY (issue_id, to_key)
);

-- 짝지을 값(상태·타입·우선순위·해결·링크 종류·사람). target이 비면 아직 안 정한 것
CREATE TABLE jira_import_value (
    job_id      BIGINT        NOT NULL REFERENCES jira_import_job (id) ON DELETE CASCADE,
    kind        VARCHAR(16)   NOT NULL,
    source_id   VARCHAR(255)  NOT NULL,
    name        VARCHAR(255)  NOT NULL,
    -- 상태는 statusCategory key, 사람은 이메일, 타입은 subtask 여부
    detail      VARCHAR(320),
    username    VARCHAR(255),
    uses        BIGINT        NOT NULL DEFAULT 0,
    target      VARCHAR(255),
    decided_by  VARCHAR(8),
    -- 이름으로 찾은 사람 후보. 관리자가 고르기 전에는 쓰지 않는다
    candidate   VARCHAR(255),
    looked_up   BOOLEAN       NOT NULL DEFAULT FALSE,
    PRIMARY KEY (job_id, kind, source_id),
    CONSTRAINT chk_jira_import_value_kind CHECK (kind IN
        ('TYPE', 'STATUS', 'PRIORITY', 'RESOLUTION', 'LINK_TYPE', 'USER')),
    CONSTRAINT chk_jira_import_value_decided CHECK (decided_by IN ('AUTO', 'ADMIN'))
);

-- 상위 이슈와 링크는 이슈를 모두 만든 뒤 한꺼번에 잇는다. 링크는 양쪽 이슈에 같은 id로 나온다(PK가 하나로 접는다)
CREATE TABLE jira_import_relation (
    job_id      BIGINT        NOT NULL REFERENCES jira_import_job (id) ON DELETE CASCADE,
    kind        VARCHAR(8)    NOT NULL,
    source_id   VARCHAR(64)   NOT NULL,
    from_key    VARCHAR(128)  NOT NULL,
    to_key      VARCHAR(128)  NOT NULL,
    link_type   VARCHAR(255),
    outcome     VARCHAR(16),
    PRIMARY KEY (job_id, kind, source_id),
    CONSTRAINT chk_jira_import_relation_kind CHECK (kind IN ('PARENT', 'LINK'))
);
CREATE INDEX idx_jira_import_relation_todo ON jira_import_relation (job_id, kind, source_id) WHERE outcome IS NULL;

-- 사람이 읽는 기록. 원본 본문은 넣지 않는다
CREATE TABLE jira_import_log (
    id          BIGSERIAL     PRIMARY KEY,
    job_id      BIGINT        NOT NULL REFERENCES jira_import_job (id) ON DELETE CASCADE,
    severity    VARCHAR(8)    NOT NULL,
    code        VARCHAR(64)   NOT NULL,
    issue_key   VARCHAR(128)  NOT NULL DEFAULT '',
    ref         VARCHAR(255)  NOT NULL DEFAULT '',
    message     VARCHAR(1000) NOT NULL,
    source_url  VARCHAR(1000),
    created_at  TIMESTAMPTZ   NOT NULL,
    CONSTRAINT uq_jira_import_log UNIQUE (job_id, code, issue_key, ref),
    CONSTRAINT chk_jira_import_log_severity CHECK (severity IN ('INFO', 'WARN', 'ERROR'))
);
CREATE INDEX idx_jira_import_log_job ON jira_import_log (job_id, severity, id);
