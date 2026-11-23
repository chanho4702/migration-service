package com.platform.migrationservice.migration.repository;

import com.platform.migrationservice.migration.model.MigrationItem;
import com.platform.migrationservice.migration.model.MigrationItemStatus;
import com.platform.migrationservice.migration.model.MigrationStage;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.TypedQuery;
import org.springframework.data.domain.Limit;

import java.util.List;

class MigrationItemRepositoryCustomImpl implements MigrationItemRepositoryCustom {

    @PersistenceContext
    private EntityManager em;

    @Override
    public List<MigrationItem> findPage(long jobId, MigrationItemStatus status, MigrationStage stage, String errorCode,
                                        int offset, int limit) {
        return query(jobId, 0, status, stage, errorCode).setFirstResult(offset).setMaxResults(limit).getResultList();
    }

    @Override
    public List<MigrationItem> findKeyset(long jobId, long after, MigrationItemStatus status, MigrationStage stage,
                                          String errorCode, Limit limit) {
        TypedQuery<MigrationItem> query = query(jobId, after, status, stage, errorCode);
        if (limit != null && limit.isLimited()) {
            query.setMaxResults(limit.max());
        }
        return query.getResultList();
    }

    private TypedQuery<MigrationItem> query(long jobId, long after, MigrationItemStatus status, MigrationStage stage,
                                            String errorCode) {
        StringBuilder jpql = new StringBuilder("select i from MigrationItem i where i.jobId = :jobId and i.id > :after");
        if (status != null) {
            jpql.append(" and i.status = :status");
        }
        if (stage != null) {
            jpql.append(" and i.stage = :stage");
        }
        if (errorCode != null) {
            jpql.append(" and i.lastErrorCode = :code");
        }
        jpql.append(" order by i.id asc");
        TypedQuery<MigrationItem> query = em.createQuery(jpql.toString(), MigrationItem.class)
                .setParameter("jobId", jobId).setParameter("after", after);
        if (status != null) {
            query.setParameter("status", status);
        }
        if (stage != null) {
            query.setParameter("stage", stage);
        }
        if (errorCode != null) {
            query.setParameter("code", errorCode);
        }
        return query;
    }
}
