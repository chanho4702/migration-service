-- WIKI-2 W2 — 첨부 바이트 경로. (V4는 노션 아카이브 색인 — BE4)
--
-- 위키가 돌려준 첨부 주소를 blob 원장에 남긴다. 재시도·재이관이 이미 끝난 첨부를 다시 보내지 않고 본문
-- 참조를 그대로 다시 쓸 수 있게 한다(주소는 위키가 정한다 — 엔진이 조립하지 않는다).
ALTER TABLE migration_blob ADD COLUMN target_inline_url VARCHAR(1024);
ALTER TABLE migration_blob ADD COLUMN target_download_url VARCHAR(1024);
-- 위키 판정(CREATED·NEW_VERSION·UNCHANGED) — 보고·대조용.
ALTER TABLE migration_blob ADD COLUMN target_outcome VARCHAR(16);
-- 업로드 세션을 새로 연 횟수(UPLOAD_GONE·무결성 실패 재전송). 상한을 넘기면 데드레터.
ALTER TABLE migration_blob ADD COLUMN session_attempts INTEGER NOT NULL DEFAULT 0 CHECK (session_attempts >= 0);
