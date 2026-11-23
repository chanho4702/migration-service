package com.platform.migrationservice.migration.confluence.archive.engine;

import com.platform.migrationservice.migration.model.MigrationSpaceMapping;
import com.platform.migrationservice.migration.repository.MigrationSpaceMappingRepository;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.migration.worker.MigrationStageWork;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 원본 스페이스 키 → 대상 위키 스페이스(사이트 내보내기의 스페이스 매핑, E-1.2 `spaceMappings`).
 *
 * <ul>
 *   <li>잡에 매핑이 없으면 잡의 대상 스페이스(DC 경로와 같다 — 스페이스 하나를 한 대상으로)</li>
 *   <li>기존 대상({@code targetSpaceId})이면 그 스페이스. 권한은 잡 생성 때 각 대상의 ADMIN으로 이미 확인했다</li>
 *   <li>새로 만들기({@code createSpace})면 {@link ArchiveSpaceProvisioner}로 만들고(키 멱등), 만든 id를 매핑 행에
 *       적어 둔다 — 다음 항목·재시작은 다시 만들지 않는다</li>
 *   <li>매핑이 있는데 이 스페이스가 빠졌으면 비재시도 실패(발견이 이미 거르므로 정상 경로에서는 오지 않는다)</li>
 * </ul>
 *
 * 캐시하지 않는다: 매핑 표는 잡당 몇 행이고 (job_id, source_space_key) PK 조회라 싸다. 메모리 캐시를 잡 id로
 * 두면 id가 재사용되는 환경(테스트의 RESTART IDENTITY, DB 복원)에서 다른 잡의 대상으로 문서가 들어간다.
 */
@Component
@RequiredArgsConstructor
public class ArchiveSpaceTargets {

    private final MigrationSpaceMappingRepository mappings;
    private final ArchiveSpaceProvisioner provisioner;
    private final JdbcTemplate jdbc;

    /** 이 항목의 원본 스페이스가 들어갈 위키 스페이스 id. */
    public long targetFor(MigrationStageWork work, String sourceSpaceKey) {
        List<MigrationSpaceMapping> all = mappings.findByKeyJobIdOrderByKeySourceSpaceKeyAsc(work.jobId());
        long target;
        if (all.isEmpty()) {
            target = work.targetSpaceId();
        } else {
            MigrationSpaceMapping mapping = all.stream()
                    .filter(m -> m.getKey().getSourceSpaceKey().equals(sourceSpaceKey))
                    .findFirst()
                    .orElseThrow(() -> MigrationStageException.permanent(ConfluenceArchiveIssues.SPACE_NOT_MAPPED));
            if (mapping.getTargetSpaceId() != null) {
                target = mapping.getTargetSpaceId();
            } else {
                target = provisioner.ensureSpace(work.requestedBy(), mapping.getCreateSpaceKey(),
                        mapping.getCreateSpaceName() == null ? mapping.getCreateSpaceKey() : mapping.getCreateSpaceName());
                // 만든 스페이스를 매핑에 못박는다(조건부 — 먼저 적은 쪽이 이긴다. 키 멱등이라 같은 값이다)
                jdbc.update("""
                        UPDATE migration_space_mapping SET target_space_id = ?
                         WHERE job_id = ? AND source_space_key = ? AND target_space_id IS NULL
                        """, target, work.jobId(), sourceSpaceKey);
            }
        }
        return target;
    }

    /** 대상 스페이스만 바꾼 작업. */
    public static MigrationStageWork withTargetSpace(MigrationStageWork w, long spaceId) {
        return new MigrationStageWork(w.jobId(), w.itemId(), w.claimToken(), w.provider(), w.sourceInstanceId(),
                w.mode(), spaceId, w.requestedBy(), w.stage(), w.externalObjectId(), w.sourceVersion(),
                w.sourceChecksum(), w.payloadRef(), w.targetPageId(), w.siblingOrder(), w.attempt(),
                w.deferredSince(), w.claimedAt());
    }
}
