package com.platform.migrationservice.migration.notion.engine;

import com.platform.migrationservice.migration.notion.api.NotionApiException;
import com.platform.migrationservice.migration.notion.export.NotionExportException;
import com.platform.migrationservice.migration.ratelimit.SourceRateLimiter;
import com.platform.migrationservice.migration.worker.MigrationStageException;

import java.time.Duration;

/**
 * 노션 공급자(내보내기·API)의 원장 코드와 실패 변환. 코드는 이슈 집계 키라 바꾸지 않는다.
 */
public final class NotionIssues {

    public static final String SOURCE_MISSING = "NOTION_SOURCE_MISSING";
    public static final String SOURCE_INVALID = "NOTION_SOURCE_INVALID";
    public static final String SNAPSHOT_INVALID = "NOTION_SNAPSHOT_INVALID";
    public static final String IR_INVALID = "NOTION_IR_INVALID";
    public static final String EXPORT_IO = "NOTION_EXPORT_IO";
    public static final String EXPORT_S3_UNSUPPORTED = "NOTION_EXPORT_S3_UNSUPPORTED";
    public static final String EXPORT_ASSET_MISSING = "NOTION_EXPORT_ASSET_MISSING";
    public static final String THROTTLED = "NOTION_THROTTLED";
    public static final String UNAVAILABLE = "NOTION_UNAVAILABLE";
    public static final String NOT_FOUND = "NOTION_NOT_FOUND";
    public static final String UNAUTHORIZED = "NOTION_UNAUTHORIZED";
    public static final String BLOCKED = "NOTION_BLOCKED";
    public static final String REJECTED = "NOTION_REJECTED";
    public static final String DATA_SOURCE_TRUNCATED = "NOTION_DATA_SOURCE_TRUNCATED";
    /** 데이터베이스 문서의 표를 행·바이트 상한에서 잘랐다(행 문서는 모두 옮긴다). */
    public static final String DATABASE_TABLE_CAPPED = "NOTION_DATABASE_TABLE_CAPPED";
    public static final String PARENT_NOT_FOUND = "NOTION_PARENT_NOT_FOUND";
    public static final String MEDIA_TRANSFER_PENDING = "NOTION_MEDIA_TRANSFER_PENDING";
    public static final String VERIFY_PAGE_MISSING = "NOTION_VERIFY_PAGE_MISSING";
    public static final String VERIFY_TITLE_MISMATCH = "NOTION_VERIFY_TITLE_MISMATCH";
    public static final String VERIFY_BODY_EMPTY = "NOTION_VERIFY_BODY_EMPTY";
    public static final String VERIFY_MARKDOWN_MISSING = "NOTION_VERIFY_MARKDOWN_MISSING";

    private NotionIssues() {
    }

    /** 아카이브 단위 실패 → 비재시도(같은 파일을 다시 읽어도 같다). 코드에 원인 종류를 싣는다. */
    public static MigrationStageException fromExport(NotionExportException exception) {
        return new MigrationStageException("NOTION_EXPORT_" + exception.code().name(), false, exception);
    }

    /**
     * 노션 API 실패 → 원장 의미. THROTTLED는 분산 제한기에 알리고 시도 횟수 없이 미룬다(기획 §C-5).
     * 404는 삭제로 보지 않는다 — 통합에 공유가 풀렸을 수도 있다(Codex §3.1).
     */
    public static MigrationStageException fromApi(NotionApiException exception, SourceRateLimiter limiter,
                                                  String sourceRef, double budget) {
        return switch (exception.kind()) {
            case THROTTLED -> {
                Duration wait = limiter == null ? exception.retryAfter()
                        : limiter.onThrottled(sourceRef, budget, exception.retryAfter(), exception.status());
                yield new MigrationStageException(THROTTLED, MigrationStageException.Kind.THROTTLED, wait, exception);
            }
            case UNAVAILABLE -> new MigrationStageException(UNAVAILABLE, true, exception);
            case NOT_FOUND -> new MigrationStageException(NOT_FOUND, false, exception);
            case UNAUTHORIZED -> new MigrationStageException(UNAUTHORIZED, false, exception);
            case BLOCKED -> new MigrationStageException(BLOCKED, false, exception);
            case REJECTED -> new MigrationStageException(REJECTED, false, exception);
        };
    }
}
