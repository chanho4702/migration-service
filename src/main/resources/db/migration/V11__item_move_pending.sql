-- V11 (BE4, Codex 72 #9): 델타가 원본의 문서 이동(부모 변경)을 위키에 반영해야 하는 항목 표시.
-- 델타 intake가 켜고, RESOLVE가 위키 이동 API(POST /pages/{id}/move)로 옮기거나 경고를 남긴 뒤 끈다.
-- 표시가 없는 항목은 이동하지 않는다 — 원본이 그대로인데 사람이 위키에서 옮긴 문서를 되돌리지 않게.
-- 파티션 부모에 추가하면 모든 파티션에 전파된다(상수 기본값이라 테이블 재작성 없음).
ALTER TABLE migration_item ADD COLUMN move_pending BOOLEAN NOT NULL DEFAULT false;
