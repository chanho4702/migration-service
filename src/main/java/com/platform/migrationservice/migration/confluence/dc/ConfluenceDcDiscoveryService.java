package com.platform.migrationservice.migration.confluence.dc;

import com.platform.migrationservice.migration.discovery.MigrationDiscoveryRunner;
import com.platform.migrationservice.migration.dto.MigrationDiscoverResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * 동기 발견(테스트·운영 도구용 얇은 창구). 관리 API는 {@link MigrationDiscoveryRunner#request}로 비동기
 * 발견을 시작하고, 이 클래스는 같은 발견을 현재 스레드에서 끝까지 돌려 집계를 돌려준다.
 */
@Service
@RequiredArgsConstructor
public class ConfluenceDcDiscoveryService {

    private final MigrationDiscoveryRunner runner;

    /**
     * 이 job의 원본을 다시 훑어 새 항목만 담는다. 이미 담긴 항목은 늘지 않는다(멱등).
     */
    public MigrationDiscoverResponse discover(long jobId, Instant now) {
        MigrationDiscoveryRunner.Tally tally = runner.runNow(jobId, now);
        return new MigrationDiscoverResponse((int) tally.discovered(), (int) tally.enqueued(),
                (int) (tally.discovered() - tally.enqueued()));
    }
}
