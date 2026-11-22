package com.platform.migrationservice.migration.worker;

import java.time.Duration;

/**
 * stage 실패. 종류가 넷이다.
 * <ul>
 *   <li>{@link Kind#RETRYABLE} — 일시 오류(5xx·네트워크). 시도 횟수를 소모하고 지수 백오프한다.</li>
 *   <li>{@link Kind#PERMANENT} — 다시 해도 같다. 즉시 데드레터.</li>
 *   <li>{@link Kind#THROTTLED} — 원본·위키가 속도를 제한했다(429·503). 시도 횟수를 소모하지 않고
 *       {@code retryAfter}만큼 미룬다(S-31). 속도 제한에 걸렸다고 항목이 데드레터가 되면 안 된다.</li>
 *   <li>{@link Kind#DEFERRED} — 선행 조건이 아직이다(부모 문서가 아직 안 옮겨짐 등). 역시 시도를 소모하지 않는다(S-29).</li>
 * </ul>
 * 메시지에 원본 본문을 넣지 않는다.
 */
public class MigrationStageException extends RuntimeException {

    public enum Kind { RETRYABLE, PERMANENT, THROTTLED, DEFERRED }

    private final String code;
    private final Kind kind;
    private final Duration retryAfter;

    public MigrationStageException(String code, boolean retryable) {
        this(code, retryable, null);
    }

    public MigrationStageException(String code, boolean retryable, Throwable cause) {
        this(code, retryable ? Kind.RETRYABLE : Kind.PERMANENT, null, cause);
    }

    public MigrationStageException(String code, Kind kind, Duration retryAfter, Throwable cause) {
        super(code, cause);
        if (code == null || code.isBlank() || code.length() > 128) {
            throw new IllegalArgumentException("code is invalid");
        }
        this.code = code;
        this.kind = kind == null ? Kind.PERMANENT : kind;
        this.retryAfter = retryAfter;
    }

    public static MigrationStageException retryable(String code) {
        return new MigrationStageException(code, true);
    }

    public static MigrationStageException permanent(String code) {
        return new MigrationStageException(code, false);
    }

    /** 속도 제한. retryAfter가 null이면 워커가 기본 대기(30초)를 쓴다. */
    public static MigrationStageException throttled(String code, Duration retryAfter) {
        return new MigrationStageException(code, Kind.THROTTLED, retryAfter, null);
    }

    /** 선행 조건 대기. delay가 null이면 워커가 경과 시간 기반(30초~10분)으로 정한다. */
    public static MigrationStageException deferred(String code, Duration delay) {
        return new MigrationStageException(code, Kind.DEFERRED, delay, null);
    }

    public String getCode() {
        return code;
    }

    public Kind getKind() {
        return kind;
    }

    /** 데드레터가 아닌 실패 — 재시도·속도 제한·대기 모두 true. */
    public boolean isRetryable() {
        return kind != Kind.PERMANENT;
    }

    /** 시도 횟수를 소모하지 않는 대기인가. */
    public boolean isDeferral() {
        return kind == Kind.THROTTLED || kind == Kind.DEFERRED;
    }

    public Duration getRetryAfter() {
        return retryAfter;
    }
}
