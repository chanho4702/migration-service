-- WIKI-2 — V3가 미리 만들어 둔 migration_archive_object(컨플 entities.xml 레코드 위치 색인)를 걷어 낸다.
-- 아카이브 색인은 잡 작업 디렉터리의 로컬 디스크 정렬 색인으로 두기로 했다(team-lead 결정) — 이 테이블을 쓰는 코드는
-- 없고, 남겨 두면 잡마다 빈 파티션이 하나씩 생긴다. 파티션 함수에서 먼저 빼고(V4 정의 기준) 부모를 지운다
-- (부모 DROP은 파티션까지 함께 지운다).

CREATE OR REPLACE FUNCTION migration_ensure_job_partitions(p_job BIGINT) RETURNS void
    LANGUAGE plpgsql AS $$
DECLARE
    parent TEXT;
    child  TEXT;
BEGIN
    FOREACH parent IN ARRAY ARRAY['migration_item', 'migration_issue', 'migration_blob',
                                  'migration_blob_part', 'migration_archive_entry'] LOOP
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
                                  'migration_archive_entry', 'migration_item'] LOOP
        EXECUTE format('DROP TABLE IF EXISTS %I', parent || '_p' || p_job);
    END LOOP;
END;
$$;

DROP TABLE IF EXISTS migration_archive_object;
