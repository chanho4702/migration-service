package com.platform.migrationservice.migration.notion.api;

import java.time.Duration;

/**
 * 노션 API 실패. 원장이 재시도 의미를 고를 수 있게 종류를 나눈다(기획 §C-5 "재시도 의미 분리").
 *
 * <ul>
 *   <li>{@link Kind#THROTTLED} — 429/529. 시도 횟수를 쓰지 않고 {@link #retryAfter()} 뒤로 미룬다.</li>
 *   <li>{@link Kind#UNAVAILABLE} — 연결 실패·타임아웃·5xx. 재시도 가능한 단계 실패.</li>
 *   <li>{@link Kind#NOT_FOUND} — 404(통합에 공유되지 않았거나 삭제). <b>삭제로 판정하지 않는다</b>(Codex §3.1).</li>
 *   <li>{@link Kind#UNAUTHORIZED} — 401/403. 토큰·공유 설정 문제라 잡 전체를 멈춰야 한다.</li>
 *   <li>{@link Kind#BLOCKED} — 429 중 {@code public_api_request_blocked}. 재시도 금지(노션 문서).</li>
 *   <li>{@link Kind#REJECTED} — 그 밖의 4xx·응답 파싱 실패. 비재시도.</li>
 * </ul>
 *
 * <p>메시지에는 경로 모양과 상태 코드만 — 토큰·본문은 넣지 않는다.</p>
 */
public class NotionApiException extends RuntimeException {

    public enum Kind { THROTTLED, UNAVAILABLE, NOT_FOUND, UNAUTHORIZED, BLOCKED, REJECTED }

    private final Kind kind;
    private final int status;
    private final String notionCode;
    private final Duration retryAfter;

    public NotionApiException(Kind kind, int status, String notionCode, Duration retryAfter, String message,
                              Throwable cause) {
        super(message, cause);
        this.kind = kind;
        this.status = status;
        this.notionCode = notionCode;
        this.retryAfter = retryAfter;
    }

    public Kind kind() {
        return kind;
    }

    public int status() {
        return status;
    }

    public String notionCode() {
        return notionCode;
    }

    /** THROTTLED일 때 원본이 준(또는 백오프로 정한) 대기 시간. 그 밖에는 null. */
    public Duration retryAfter() {
        return retryAfter;
    }

    public boolean retryable() {
        return kind == Kind.THROTTLED || kind == Kind.UNAVAILABLE;
    }
}
