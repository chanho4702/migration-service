package com.platform.migrationservice.migration.repository;

import com.platform.migrationservice.migration.model.MigrationItem;
import com.platform.migrationservice.migration.model.MigrationItemStatus;
import com.platform.migrationservice.migration.report.MigrationStageCount;
import com.platform.migrationservice.migration.report.MigrationStatusCount;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 항목 원장의 JPA 창구 — 단건·관리 화면용. 핫 패스(claim·결과 반영·하트비트)는
 * {@link com.platform.migrationservice.migration.ledger.MigrationLedger}의 네이티브 SQL이다.
 */
public interface MigrationItemRepository extends JpaRepository<MigrationItem, Long>, MigrationItemRepositoryCustom {
    Optional<MigrationItem> findByJobIdAndSourceKey(Long jobId, String sourceKey);

    List<MigrationItem> findByJobIdAndStatusOrderByIdAsc(Long jobId, MigrationItemStatus status);

    boolean existsByJobIdAndStatusIn(Long jobId, Collection<MigrationItemStatus> statuses);

    long countByJobId(Long jobId);

    List<MigrationItem> findByStatusAndLeaseExpiresAtLessThanEqualOrderByIdAsc(
            MigrationItemStatus status, Instant cutoff, Pageable pageable);

    /**
     * 실패 항목 표(W29). status·stage는 둘 다 선택이라 null이면 그 조건을 무시한다 —
     * 필터 조합마다 파생 쿼리를 하나씩 두면 네 벌이 되고, 하나만 고쳐도 나머지가 어긋난다.
     */
    @Query("""
            select i from MigrationItem i
             where i.jobId = :jobId
               and (:status is null or i.status = :status)
               and (:stage is null or i.stage = :stage)
             order by i.id asc
            """)
    List<MigrationItem> findFiltered(
            @Param("jobId") Long jobId,
            @Param("status") MigrationItemStatus status,
            @Param("stage") com.platform.migrationservice.migration.model.MigrationStage stage,
            Pageable pageable);

    @Query("""
            select new com.platform.migrationservice.migration.report.MigrationStatusCount(i.status, count(i))
              from MigrationItem i
             where i.jobId = :jobId
             group by i.status
            """)
    List<MigrationStatusCount> countByStatus(@Param("jobId") Long jobId);

    @Query("""
            select new com.platform.migrationservice.migration.report.MigrationStageCount(i.stage, count(i))
              from MigrationItem i
             where i.jobId = :jobId
             group by i.stage
            """)
    List<MigrationStageCount> countByStage(@Param("jobId") Long jobId);
}
