package com.platform.migrationservice.migration.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;


import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;

/**
 * item 하나의 단계 산출물. checksum은 본문의 SHA-256이고, 재실행 시 "같은 것을 또 만들었는가"를
 * 이 값으로 판단한다 — 본문 전체를 문자열 비교하면 500페이지 스페이스에서 비용이 그대로 든다.
 */
@Entity
@Table(name = "migration_payload", uniqueConstraints =
        @UniqueConstraint(name = "uk_migration_payload", columnNames = {"item_id", "kind"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MigrationPayload {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "item_id", nullable = false, updatable = false)
    private Long itemId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16, updatable = false)
    private MigrationPayloadKind kind;

    /** 옛 행(V3 이전)만 본문을 DB에 둔다. 새 행은 {@link #storageRef}의 파일(gzip)이다(S-09). */
    @Column(columnDefinition = "text")
    private String body;

    /** 페이로드 저장소 안의 상대 경로. job_id는 트리거가 항목에서 채운다(V3). */
    @Column(name = "storage_ref", length = 1024)
    private String storageRef;

    @Column(name = "size_bytes", nullable = false)
    private Long sizeBytes;

    @Column(nullable = false, length = 64)
    private String checksum;

    /**
     * 이 산출물을 만든 시각. @CreationTimestamp를 쓰지 않는 이유는 재실행이 같은 행을 덮어쓰기
     * 때문이다 — 그 경우 "언제 원본을 읽었는가"는 첫 실행이 아니라 마지막 실행의 시각이어야 한다.
     * IR의 source.capturedAt이 이 값을 그대로 받는다.
     */
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public static MigrationPayload of(Long itemId, MigrationPayloadKind kind, String body) {
        MigrationPayload payload = new MigrationPayload();
        payload.itemId = requireNonNull(itemId, "itemId");
        payload.kind = requireNonNull(kind, "kind");
        payload.replace(body);
        return payload;
    }

    /** 파일 저장소에 둔 산출물의 참조 행. */
    public static MigrationPayload stored(Long itemId, MigrationPayloadKind kind, String storageRef,
                                          long sizeBytes, String checksum) {
        MigrationPayload payload = new MigrationPayload();
        payload.itemId = requireNonNull(itemId, "itemId");
        payload.kind = requireNonNull(kind, "kind");
        payload.replaceStored(storageRef, sizeBytes, checksum);
        return payload;
    }

    /** 재실행이 같은 자리를 덮어쓴다 — 종류별로 최신 산출물 하나만 남는다. */
    public void replace(String body) {
        if (body == null) {
            throw new IllegalArgumentException("body is required");
        }
        this.body = body;
        this.storageRef = null;
        this.sizeBytes = (long) body.getBytes(StandardCharsets.UTF_8).length;
        this.checksum = sha256(body);
        this.createdAt = Instant.now();
    }

    public void replaceStored(String storageRef, long sizeBytes, String checksum) {
        if (storageRef == null || storageRef.isBlank()) {
            throw new IllegalArgumentException("storageRef is required");
        }
        this.body = null;
        this.storageRef = storageRef;
        this.sizeBytes = sizeBytes;
        this.checksum = requireNonNull(checksum, "checksum");
        this.createdAt = Instant.now();
    }

    public static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static <T> T requireNonNull(T value, String name) {
        if (value == null) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }
}
