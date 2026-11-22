package com.platform.migrationservice.migration.confluence.archive.source;

import com.platform.migrationservice.migration.confluence.archive.ArchiveCodes;
import com.platform.migrationservice.migration.confluence.archive.ArchiveException;

/**
 * `s3://bucket/key` 해석. 버킷 이름 규칙(소문자·숫자·`.-`, 3~63자)과 빈 키를 거부한다.
 */
public record S3ArchiveLocation(String bucket, String key) {

    public static S3ArchiveLocation parse(String uri) {
        if (uri == null || !uri.startsWith("s3://")) {
            throw new ArchiveException(ArchiveCodes.SOURCE_UNSUPPORTED, "not an s3 uri");
        }
        String rest = uri.substring("s3://".length());
        int slash = rest.indexOf('/');
        if (slash <= 0 || slash == rest.length() - 1) {
            throw new ArchiveException(ArchiveCodes.SOURCE_UNSUPPORTED, "s3 uri needs bucket and key");
        }
        String bucket = rest.substring(0, slash);
        String key = rest.substring(slash + 1);
        if (!bucket.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]") || key.indexOf('\0') >= 0) {
            throw new ArchiveException(ArchiveCodes.SOURCE_UNSUPPORTED, "invalid s3 bucket or key");
        }
        return new S3ArchiveLocation(bucket, key);
    }
}
