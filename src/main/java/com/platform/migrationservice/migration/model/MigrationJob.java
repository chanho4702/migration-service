package com.platform.migrationservice.migration.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.Instant;

@Entity
@Table(name = "migration_job")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MigrationJob {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32, updatable = false)
    private MigrationProvider provider;

    @Column(name = "source_instance_id", nullable = false, length = 255, updatable = false)
    private String sourceInstanceId;

    @Column(name = "target_space_id")
    private Long targetSpaceId;

    @Column(name = "requested_by", nullable = false, updatable = false)
    private Long requestedBy;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16, updatable = false)
    private MigrationJobMode mode;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private MigrationJobStatus status;

    /** 잡 옵션(JSON, 비밀 없음) — {@link MigrationJobOptions}가 읽는다. null이면 전부 기본값. */
    @Column(name = "options_json", columnDefinition = "text")
    private String optionsJson;

    /*
     * 발견 상태는 읽기 전용 매핑이다 — 쓰는 곳은 MigrationDiscoveryRunner(JDBC) 하나뿐이고, 엔티티 저장이
     * 오래된 값을 덮어쓰지 않게 insertable/updatable을 끈다.
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "discovery_state", length = 16, insertable = false, updatable = false)
    private MigrationDiscoveryState discoveryState;

    @Column(name = "discovery_error", length = 128, insertable = false, updatable = false)
    private String discoveryError;

    @Column(name = "discovery_started_at", insertable = false, updatable = false)
    private Instant discoveryStartedAt;

    @Column(name = "discovery_finished_at", insertable = false, updatable = false)
    private Instant discoveryFinishedAt;

    public MigrationDiscoveryState getDiscoveryState() {
        return discoveryState == null ? MigrationDiscoveryState.IDLE : discoveryState;
    }

    @Column(name = "payload_purge_after")
    private Instant payloadPurgeAfter;

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "lock_version", nullable = false)
    private Long lockVersion;

    public static MigrationJob create(MigrationProvider provider, String sourceInstanceId,
                                      Long targetSpaceId, Long requestedBy, MigrationJobMode mode) {
        MigrationJob job = new MigrationJob();
        job.provider = MigrationSourceKey.require(provider, "provider");
        job.sourceInstanceId = MigrationSourceKey.requireText(sourceInstanceId, "sourceInstanceId", 255);
        // 새 스페이스만 만드는 잡은 시작 때 만든 스페이스로 채운다(bindTargetSpace) — 생성 시점에는 비어 있을 수 있다.
        job.targetSpaceId = targetSpaceId;
        job.requestedBy = MigrationSourceKey.require(requestedBy, "requestedBy");
        job.mode = MigrationSourceKey.require(mode, "mode");
        job.status = MigrationJobStatus.PENDING;
        return job;
    }

    /** 시작 때 "새로 만들기" 매핑으로 만든 스페이스를 기본 대상으로(대상 없이 만든 잡). */
    public void bindTargetSpace(long spaceId) {
        if (targetSpaceId == null) {
            targetSpaceId = spaceId;
        }
    }

    public void applyOptions(String optionsJson) {
        this.optionsJson = optionsJson;
    }

    /** 관리자 일시정지(전환일 운영). 진행 중이던 항목은 끝까지 가고, 새로 집지 않는다. */
    public void pause() {
        requireStatus(MigrationJobStatus.RUNNING);
        status = MigrationJobStatus.PAUSED;
    }

    public void resume() {
        requireStatus(MigrationJobStatus.PAUSED);
        status = MigrationJobStatus.RUNNING;
    }

    public void schedulePayloadPurge(Instant after) {
        this.payloadPurgeAfter = after;
    }

    public void start(Instant now) {
        requireStatus(MigrationJobStatus.PENDING);
        startedAt = MigrationSourceKey.require(now, "now");
        status = MigrationJobStatus.RUNNING;
    }

    public void complete(Instant now) {
        requireStatus(MigrationJobStatus.RUNNING);
        completedAt = MigrationSourceKey.require(now, "now");
        status = MigrationJobStatus.COMPLETED;
    }

    /** 승인된 손실(건너뛴 항목)만 남기고 끝났다(W5). */
    public void completeWithWarnings(Instant now) {
        requireStatus(MigrationJobStatus.RUNNING);
        completedAt = MigrationSourceKey.require(now, "now");
        status = MigrationJobStatus.COMPLETED_WITH_WARNINGS;
    }

    /** 끝난 잡의 데드레터를 다시 돌린다(W5) — 마감을 풀고 RUNNING으로. */
    public void reopen() {
        if (status != MigrationJobStatus.FAILED && status != MigrationJobStatus.COMPLETED
                && status != MigrationJobStatus.COMPLETED_WITH_WARNINGS) {
            throw new IllegalStateException("Migration job cannot reopen from " + status);
        }
        completedAt = null;
        status = MigrationJobStatus.RUNNING;
    }

    /** 실패로 끝난 잡의 남은 데드레터를 관리자가 전부 건너뛰었다 — 결말을 "경고와 함께 완료"로 고친다. */
    public void settleWithWarnings() {
        if (status == MigrationJobStatus.FAILED) {
            status = MigrationJobStatus.COMPLETED_WITH_WARNINGS;
        }
    }

    public void fail(Instant now) {
        if (status != MigrationJobStatus.PENDING && status != MigrationJobStatus.RUNNING
                && status != MigrationJobStatus.PAUSED) {
            throw new IllegalStateException("Migration job cannot fail from " + status);
        }
        Instant occurredAt = MigrationSourceKey.require(now, "now");
        if (startedAt == null) {
            startedAt = occurredAt;
        }
        completedAt = occurredAt;
        status = MigrationJobStatus.FAILED;
    }

    public void cancel(Instant now) {
        if (status != MigrationJobStatus.PENDING && status != MigrationJobStatus.RUNNING
                && status != MigrationJobStatus.PAUSED) {
            throw new IllegalStateException("Migration job cannot cancel from " + status);
        }
        Instant occurredAt = MigrationSourceKey.require(now, "now");
        if (startedAt == null) {
            startedAt = occurredAt;
        }
        completedAt = occurredAt;
        status = MigrationJobStatus.CANCELLED;
    }

    private void requireStatus(MigrationJobStatus expected) {
        if (status != expected) {
            throw new IllegalStateException("Migration job must be " + expected + " but was " + status);
        }
    }
}
