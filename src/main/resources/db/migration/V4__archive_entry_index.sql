-- =============================================================================================
-- V4 — 아카이브 엔트리 색인을 원장으로(WIKI-2, 2TB 기준 AC-1 "힙은 데이터 크기와 무관")
--
-- zip 아카이브(노션 HTML 내보내기 — 컨플 XML 백업도 같은 모양으로 쓸 수 있다)의 엔트리 색인
-- "정본 경로 → 파트·로컬 헤더 오프셋·크기·CRC"를 노드 메모리가 아니라 잡 파티션 테이블에 둔다.
-- 수천만 엔트리여도 노드 힙은 그대로이고, 색인은 첫 노드 한 곳만 만든다(빌드 lease — 아래 상태 테이블).
-- 다른 노드·재시작은 READY 행을 보고 다시 만들지 않는다.
--
-- 테이블 둘:
--   migration_archive_index — 잡당 1행. 빌드 상태(BUILDING|READY|FAILED)·소유 노드·lease·지문·요약.
--   migration_archive_entry — 잡 파티션(job_id LIST). 엔트리 한 행 = 경로 해시 PK.
-- V3의 migration_archive_object(컨플 entities.xml 레코드 위치용, 지금 쓰는 코드 없음)와는 다른 층이다 —
-- 이 테이블은 "zip 안 파일"의 색인이고, 그 테이블은 "XML 안 레코드"의 색인이다.
-- =============================================================================================

CREATE TABLE migration_archive_index (
    job_id            BIGINT        PRIMARY KEY REFERENCES migration_job (id) ON DELETE CASCADE,
    -- 아카이브 종류(NOTION_EXPORT·CONFLUENCE_ARCHIVE). 리더 계층이 자기 것만 읽는다.
    format            VARCHAR(32)   NOT NULL,
    -- 파트 목록 지문(경로·크기·수정 시각의 SHA-256). 원본 파일이 바뀌면 색인을 다시 만든다.
    fingerprint       VARCHAR(64)   NOT NULL CHECK (fingerprint ~ '^[a-f0-9]{64}$'),
    state             VARCHAR(16)   NOT NULL CHECK (state IN ('BUILDING', 'READY', 'FAILED')),
    owner             VARCHAR(64),
    lease_expires_at  TIMESTAMPTZ,
    -- 이 잡에서 색인을 (다시) 만들기 시작한 횟수 — 재시작·노드 교체가 재빌드를 부르는지 관측한다.
    build_count       INTEGER       NOT NULL DEFAULT 0 CHECK (build_count >= 0),
    entries           BIGINT        NOT NULL DEFAULT 0,
    pages             BIGINT        NOT NULL DEFAULT 0,
    assets            BIGINT        NOT NULL DEFAULT 0,
    declared_bytes    BIGINT        NOT NULL DEFAULT 0,
    -- 발견 요약(파트 수·사이트맵 유무·이슈 표본·이슈 총수) JSON. 본문은 담지 않는다.
    summary_json      TEXT,
    error_code        VARCHAR(128),
    started_at        TIMESTAMPTZ,
    finished_at       TIMESTAMPTZ,
    updated_at        TIMESTAMPTZ   NOT NULL DEFAULT now()
);

CREATE TABLE migration_archive_entry (
    job_id               BIGINT       NOT NULL,
    -- 정본 경로(슬래시·NFC·앞 슬래시 없음)의 SHA-256 hex. 조회 키.
    path_key             CHAR(64)     NOT NULL CHECK (path_key ~ '^[a-f0-9]{64}$'),
    -- 정본 경로 원문 — 해시 대조·관리 화면·디버깅용. 조회는 path_key로만 한다.
    path                 TEXT         NOT NULL CHECK (path <> ''),
    part                 INTEGER      NOT NULL CHECK (part >= 1),
    local_header_offset  BIGINT       NOT NULL CHECK (local_header_offset >= 0),
    compressed_size      BIGINT       NOT NULL CHECK (compressed_size >= 0),
    size                 BIGINT       NOT NULL CHECK (size >= 0),
    method               SMALLINT     NOT NULL CHECK (method >= 0),
    crc32                BIGINT       NOT NULL CHECK (crc32 >= 0),
    -- PAGE = 노션 페이지 HTML, ASSET = 그 밖의 파일(첨부·이미지·CSV)
    kind                 VARCHAR(8)   NOT NULL CHECK (kind IN ('PAGE', 'ASSET')),
    page_id              VARCHAR(64),
    synthetic_id         BOOLEAN      NOT NULL DEFAULT false,
    -- 사이트맵(index.html) 중첩 목록이 알려 준 부모 페이지 id — 디렉터리 구조보다 우선
    sitemap_parent_id    VARCHAR(64),
    CONSTRAINT pk_migration_archive_entry PRIMARY KEY (job_id, path_key),
    CONSTRAINT fk_migration_archive_entry_job FOREIGN KEY (job_id) REFERENCES migration_job (id)
        ON DELETE CASCADE
) PARTITION BY LIST (job_id);

-- 파티션 관리 함수에 새 테이블을 더한다(V3 본문 + migration_archive_entry).
CREATE OR REPLACE FUNCTION migration_ensure_job_partitions(p_job BIGINT) RETURNS void
    LANGUAGE plpgsql AS $$
DECLARE
    parent TEXT;
    child  TEXT;
BEGIN
    FOREACH parent IN ARRAY ARRAY['migration_item', 'migration_issue', 'migration_blob',
                                  'migration_blob_part', 'migration_archive_object',
                                  'migration_archive_entry'] LOOP
        child := parent || '_p' || p_job;
        IF to_regclass(child) IS NULL THEN
            EXECUTE format('CREATE TABLE %I (LIKE %I INCLUDING DEFAULTS INCLUDING CONSTRAINTS)',
                           child, parent);
            IF parent IN ('migration_item', 'migration_blob') THEN
                EXECUTE format('ALTER TABLE %I SET (fillfactor = 80)', child);
            END IF;
            EXECUTE format('ALTER TABLE %I ATTACH PARTITION %I FOR VALUES IN (%s)', parent, child, p_job);
        END IF;
    END LOOP;
END;
$$;

CREATE OR REPLACE FUNCTION migration_drop_job_partitions(p_job BIGINT) RETURNS void
    LANGUAGE plpgsql AS $$
DECLARE
    parent TEXT;
BEGIN
    FOREACH parent IN ARRAY ARRAY['migration_blob_part', 'migration_blob', 'migration_issue',
                                  'migration_archive_object', 'migration_archive_entry',
                                  'migration_item'] LOOP
        EXECUTE format('DROP TABLE IF EXISTS %I', parent || '_p' || p_job);
    END LOOP;
END;
$$;

-- 이미 있는 잡에도 새 파티션.
SELECT migration_ensure_job_partitions(id) FROM migration_job;
