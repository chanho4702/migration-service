package com.platform.migrationservice.migration.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.Instant;

/**
 * job 하나가 바라보는 원본. job과 1:1이라 job_id가 곧 PK다.
 *
 * DC REST면 baseUrl·spaceKey·authToken, 아카이브·노션이면 configJson(위치 등 비밀 아닌 값) + 필요 시
 * authToken(노션 토큰·S3 자격증명 JSON)을 쓴다.
 *
 * <p>authToken은 DB에 **암호문**으로 저장된다(AES-256-GCM, 키 {@code MIGRATION_SECRET_KEY}, C-8).
 * 엔티티에서는 {@link com.platform.migrationservice.migration.secret.SecretAttributeConverter}가
 * 투명하게 풀어 준다. 잡이 끝나면 {@link #forgetCredentials}로 파기한다. 어떤 응답 DTO에도 이 값을
 * 싣지 않는다(기획 P8).
 */
@Entity
@Table(name = "migration_source")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MigrationSource {

    @Id
    @Column(name = "job_id", nullable = false, updatable = false)
    private Long jobId;

    @Column(name = "base_url", length = 512)
    private String baseUrl;

    @Column(name = "space_key", length = 255)
    private String spaceKey;

    @jakarta.persistence.Convert(converter = com.platform.migrationservice.migration.secret.SecretAttributeConverter.class)
    @Column(name = "auth_token", columnDefinition = "text")
    private String authToken;

    @Column(name = "config_json", columnDefinition = "text")
    private String configJson;

    @Column(name = "credentials_forgotten_at")
    private Instant credentialsForgottenAt;

    @Column(name = "discovered_count", nullable = false)
    private Integer discoveredCount;

    @Column(name = "discovered_at")
    private Instant discoveredAt;

    @Column(name = "source_space_name", length = 255)
    private String sourceSpaceName;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "lock_version", nullable = false)
    private Long lockVersion;

    public static MigrationSource of(Long jobId, String baseUrl, String spaceKey, String authToken) {
        MigrationSource source = new MigrationSource();
        source.jobId = require(jobId, "jobId");
        source.baseUrl = requireText(baseUrl, "baseUrl", 512);
        source.spaceKey = requireText(spaceKey, "spaceKey", 255);
        source.authToken = requireText(authToken, "authToken", 4096);
        source.discoveredCount = 0;
        return source;
    }

    /** 아카이브·노션 원본 — 위치(JSON)와 선택 비밀. */
    public static MigrationSource ofConfig(Long jobId, String configJson, String secret) {
        MigrationSource source = new MigrationSource();
        source.jobId = require(jobId, "jobId");
        source.configJson = configJson;
        source.authToken = secret == null || secret.isBlank() ? null : requireText(secret, "secret", 16384);
        source.discoveredCount = 0;
        return source;
    }

    /** 비밀을 파기한다(잡 완료·취소 시 기본, C-8). 델타가 필요하면 관리자가 다시 넣는다. */
    public boolean forgetCredentials(Instant now) {
        if (authToken == null) {
            return false;
        }
        authToken = null;
        credentialsForgottenAt = require(now, "now");
        return true;
    }

    /** 파기한 비밀을 다시 넣는다(델타·데드레터 재시도 전). */
    public void replaceCredentials(String secret) {
        this.authToken = requireText(secret, "secret", 16384);
        this.credentialsForgottenAt = null;
    }

    /** 발견 결과를 기록한다. 재발견은 누적이 아니라 그 시점의 총계로 덮어쓴다. */
    public void recordDiscovery(int discoveredCount, String sourceSpaceName, Instant now) {
        if (discoveredCount < 0) {
            throw new IllegalArgumentException("discoveredCount must not be negative");
        }
        this.discoveredCount = discoveredCount;
        this.discoveredAt = require(now, "now");
        if (sourceSpaceName != null && !sourceSpaceName.isBlank()) {
            String trimmed = sourceSpaceName.trim();
            this.sourceSpaceName = trimmed.length() <= 255 ? trimmed : trimmed.substring(0, 255);
        }
    }

    private static String requireText(String value, String name, int maxLength) {
        if (value == null || value.isBlank() || value.length() > maxLength) {
            throw new IllegalArgumentException(name + " is invalid");
        }
        return value;
    }

    private static <T> T require(T value, String name) {
        if (value == null) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }
}
