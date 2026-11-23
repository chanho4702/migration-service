package com.platform.migrationservice.migration.confluence.archive.engine;

/**
 * 스페이스 매핑의 "새로 만들기"(createSpace)를 위키에 만드는 포트 — 위키 `POST /internal/wiki/import/spaces`(E-2.8, 키 멱등).
 *
 * <p>기본 구현은 {@code WikiImportApi.createSpace}다({@code ConfluenceArchiveStageHandlers}). 보통은 잡 시작
 * ({@code MigrationJobService.createMappedSpaces})이 매핑을 먼저 풀어 두므로, 이 포트는 그 사이에 매핑이 비어 있던
 * 경우의 안전망이다. 실패를 잡 대상 스페이스로 조용히 떨어뜨리지 않는다(문서가 엉뚱한 스페이스에 쌓인다).</p>
 */
public interface ArchiveSpaceProvisioner {

    /** 같은 key가 있으면 그 스페이스를, 없으면 새로 만들어 id를 돌려준다. */
    long ensureSpace(long actorId, String key, String name);
}
