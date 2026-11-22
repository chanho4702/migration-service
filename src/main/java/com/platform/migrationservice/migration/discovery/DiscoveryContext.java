package com.platform.migrationservice.migration.discovery;

import com.platform.migrationservice.migration.model.MigrationSource;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 발견기({@link MigrationDiscoverySource})가 쓰는 원장 창구. 재개 가능성은 여기서 나온다 —
 * 배치와 커서를 **한 트랜잭션**으로 넣으므로, 어느 시점에 죽어도 다음 실행은 마지막으로 커밋한 커서부터 잇는다.
 */
public interface DiscoveryContext {

    long jobId();

    /** 발견을 요청한 시각(테스트 시계). */
    Instant now();

    /** 원본 접속·위치. 비밀(authToken)은 복호화된 값이다 — 로그에 남기지 않는다. */
    MigrationSource source();

    /** 이 순회 축의 마지막 커서. 처음이면 비어 있다. */
    Optional<String> cursor(String cursorKey);

    /** 이 축이 이미 끝났는가(재개 시 건너뛴다). */
    boolean isDone(String cursorKey);

    /**
     * 문서 배치를 넣고 커서를 같은 트랜잭션에서 옮긴다. 이미 있는 항목은 형제 순서·부모만 갱신한다.
     *
     * @return 이번 배치에서 새로 담긴 수
     */
    int accept(String cursorKey, String nextCursor, List<DiscoveredItem> batch);

    /** 첨부 배치(W2). 소속 문서 항목이 없으면 그 첨부는 건너뛰고 그 수를 돌려준다. */
    int acceptBlobs(List<DiscoveredBlob> blobs);

    /** 이 축을 끝냈다고 기록한다. */
    void markDone(String cursorKey, String finalCursor);

    /** 원본 스페이스·워크스페이스 이름(관리 화면 표시용). */
    void recordSourceName(String name);

    /**
     * 계속해도 되는가. 잡이 취소됐거나 이 노드가 발견 lease를 잃었으면 false — 발견기는 즉시 돌아온다.
     * 호출할 때 lease도 연장한다(배치마다 부르면 된다).
     */
    boolean keepGoing();
}
