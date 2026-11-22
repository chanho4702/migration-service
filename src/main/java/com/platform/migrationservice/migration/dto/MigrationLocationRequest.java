package com.platform.migrationservice.migration.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 아카이브 원본의 위치(CONFLUENCE_ARCHIVE·NOTION_EXPORT). 브라우저 업로드는 없다 — 서버 마운트 경로
 * ({@code MIGRATION_SOURCE_DIR} 아래 상대경로) 또는 S3 URI로만 지정한다.
 *
 * @param kind        MOUNT | S3
 * @param path        MOUNT일 때 허용 루트 아래 상대경로(zip 파일 또는 디렉터리)
 * @param uri         S3일 때 {@code s3://bucket/key}
 * @param credentials S3 자격증명(선택). 암호화돼 저장되고 응답에 다시 나오지 않는다
 * @param parts       노션 멀티파트 내보내기의 파트 매니페스트(선택, 순서대로)
 */
public record MigrationLocationRequest(
        @NotNull Kind kind,
        @Size(max = 1024) String path,
        @Size(max = 2048) String uri,
        @Valid S3Credentials credentials,
        @Valid @Size(max = 10000) List<Part> parts) {

    public enum Kind { MOUNT, S3 }

    public record S3Credentials(@Size(max = 256) String accessKeyId, @Size(max = 512) String secretAccessKey,
                                @Size(max = 64) String region, @Size(max = 512) String endpoint) {
    }

    public record Part(@Size(max = 1024) String path, @Size(max = 2048) String uri, Long sizeBytes,
                       @Size(max = 64) String sha256) {
    }
}
