package com.platform.migrationservice.migration.notion.export;

/**
 * 아카이브 단위 실패. 메시지는 사용자 노출용 한국어이고, {@link #detail()}은 운영 로그용(경로·수치)이다.
 * detail에는 본문을 넣지 않는다 — 엔트리 이름·오프셋·한도 값만.
 */
public class NotionExportException extends RuntimeException {

    private final NotionExportErrorCode code;
    private final String detail;

    public NotionExportException(NotionExportErrorCode code, String detail) {
        super(code.message());
        this.code = code;
        this.detail = detail;
    }

    public NotionExportException(NotionExportErrorCode code, String detail, Throwable cause) {
        super(code.message(), cause);
        this.code = code;
        this.detail = detail;
    }

    public NotionExportErrorCode code() {
        return code;
    }

    public String detail() {
        return detail;
    }
}
