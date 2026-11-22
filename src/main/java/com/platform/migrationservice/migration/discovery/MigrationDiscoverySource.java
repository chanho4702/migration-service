package com.platform.migrationservice.migration.discovery;

import com.platform.migrationservice.migration.model.MigrationProvider;

/**
 * 공급자별 발견기 — **엔진 확장 지점**(30_backend_contract.md "E-1 엔진 내부 확장 지점").
 *
 * <p>규칙:
 * <ul>
 *   <li>전부 메모리에 모으지 않는다. 원본을 페이지 단위로 읽어 {@link DiscoveryContext#accept}로 흘린다.</li>
 *   <li>재개 가능해야 한다. 시작할 때 {@link DiscoveryContext#cursor}를 읽어 그 다음부터 잇는다.</li>
 *   <li>상한에서 자르지 않는다(S-22). 원본이 1,000만 건이면 1,000만 건을 넣는다.</li>
 *   <li>원본 오류는 {@link com.platform.migrationservice.migration.worker.MigrationStageException}으로 던진다 —
 *       THROTTLED면 러너가 기다렸다가 같은 커서에서 다시 부른다.</li>
 * </ul>
 */
public interface MigrationDiscoverySource {

    MigrationProvider provider();

    void discover(DiscoveryContext context);
}
