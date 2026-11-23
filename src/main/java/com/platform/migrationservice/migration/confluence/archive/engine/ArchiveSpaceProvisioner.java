package com.platform.migrationservice.migration.confluence.archive.engine;

/**
 * 스페이스 매핑의 "새로 만들기"(createSpace)를 위키에 만드는 포트 — 위키 `POST /internal/wiki/import/spaces`(E-2.8, 키 멱등).
 *
 * <p>엔진 위키 클라이언트({@code WikiImportApi})에 스페이스 생성이 들어오면(BE1 W3) 그 구현이 이 빈을 대체한다.
 * 기본 구현({@link Unsupported})은 만들지 않고 비재시도 실패를 낸다 — 조용히 잡 대상 스페이스로 떨어뜨리면
 * 문서가 엉뚱한 스페이스에 쌓인다.</p>
 */
public interface ArchiveSpaceProvisioner {

    /** 같은 key가 있으면 그 스페이스를, 없으면 새로 만들어 id를 돌려준다. */
    long ensureSpace(long actorId, String key, String name);

    final class Unsupported implements ArchiveSpaceProvisioner {
        @Override
        public long ensureSpace(long actorId, String key, String name) {
            throw com.platform.migrationservice.migration.worker.MigrationStageException.permanent(
                    ConfluenceArchiveIssues.SPACE_CREATE_UNSUPPORTED);
        }
    }
}
