package com.platform.migrationservice.migration.confluence.archive;

import com.platform.migrationservice.migration.worker.MigrationStageException;

/**
 * 아카이브를 읽다가 멈춰야 하는 실패. 코드는 {@link ArchiveCodes}의 안정 문자열이고, 메시지에 원본
 * 본문이나 파일 내용은 담지 않는다(경로·id 같은 위치 정보만).
 *
 * 아카이브는 우리 디스크(또는 버킷)에 고정된 불변 원본이라 같은 입력을 다시 읽어도 결과가 같다 —
 * 그래서 기본은 비재시도다. 입출력 오류처럼 다시 읽으면 나을 수 있는 것만 retryable로 만든다.
 */
public class ArchiveException extends RuntimeException {

    private final String code;
    private final boolean retryable;

    public ArchiveException(String code, String detail) {
        this(code, detail, false, null);
    }

    public ArchiveException(String code, String detail, boolean retryable, Throwable cause) {
        super(detail == null ? code : code + ": " + detail, cause);
        this.code = code;
        this.retryable = retryable;
    }

    public static ArchiveException io(String detail, Throwable cause) {
        return new ArchiveException(ArchiveCodes.IO_FAILED, detail, true, cause);
    }

    public String getCode() {
        return code;
    }

    public boolean isRetryable() {
        return retryable;
    }

    /** 엔진 단계 실패로 옮긴다 — 핸들러 어댑터가 쓴다. */
    public MigrationStageException toStageException() {
        return new MigrationStageException(code, retryable, this);
    }
}
