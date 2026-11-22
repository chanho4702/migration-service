package com.platform.migrationservice.migration.model;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.time.Instant;

/** 사이트 단위 이관의 스페이스 매핑(원본 스페이스 → 기존 대상 또는 새로 만들 대상). */
@Entity
@Table(name = "migration_space_mapping")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MigrationSpaceMapping {

    @EmbeddedId
    private Key key;

    @Column(name = "target_space_id")
    private Long targetSpaceId;

    @Column(name = "create_space_key", length = 64)
    private String createSpaceKey;

    @Column(name = "create_space_name", length = 255)
    private String createSpaceName;

    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private Instant createdAt;

    public static MigrationSpaceMapping of(long jobId, String sourceSpaceKey, Long targetSpaceId,
                                           String createKey, String createName) {
        if (targetSpaceId == null && (createKey == null || createKey.isBlank())) {
            throw new IllegalArgumentException("대상 스페이스 또는 새로 만들 스페이스가 필요합니다: " + sourceSpaceKey);
        }
        MigrationSpaceMapping mapping = new MigrationSpaceMapping();
        mapping.key = new Key(jobId, sourceSpaceKey);
        mapping.targetSpaceId = targetSpaceId;
        mapping.createSpaceKey = createKey;
        mapping.createSpaceName = createName;
        return mapping;
    }

    /** 새로 만든 스페이스의 id를 붙인다(W3 위키 POST /spaces 결과). */
    public void bindCreatedSpace(long spaceId) {
        this.targetSpaceId = spaceId;
    }

    @Embeddable
    @Getter
    @EqualsAndHashCode
    @NoArgsConstructor(access = AccessLevel.PROTECTED)
    public static class Key implements Serializable {
        @Column(name = "job_id", nullable = false)
        private Long jobId;

        @Column(name = "source_space_key", nullable = false, length = 255)
        private String sourceSpaceKey;

        public Key(Long jobId, String sourceSpaceKey) {
            this.jobId = jobId;
            this.sourceSpaceKey = sourceSpaceKey;
        }
    }
}
