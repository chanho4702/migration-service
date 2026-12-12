package com.platform.migrationservice.jira;

import java.util.Map;

/** 원장·화면에 남는 오류 코드와 사람이 읽는 문구. */
final class JiraCodes {
    static final String UNAVAILABLE = "JIRA_UNAVAILABLE";
    static final String THROTTLED = "JIRA_THROTTLED";
    static final String AUTH = "JIRA_AUTH";
    static final String FORBIDDEN = "JIRA_FORBIDDEN";
    static final String NOT_FOUND = "JIRA_NOT_FOUND";
    static final String REDIRECT_REFUSED = "JIRA_REDIRECT_REFUSED";
    static final String INVALID_RESPONSE = "JIRA_INVALID_RESPONSE";
    static final String BAD_REQUEST = "JIRA_BAD_REQUEST";
    static final String RESPONSE_TOO_LARGE = "JIRA_RESPONSE_TOO_LARGE";
    static final String VALUE_UNMAPPED = "VALUE_UNMAPPED";
    static final String KEY_CONFLICT = "KEY_CONFLICT";
    static final String ALM_UNAVAILABLE = "ALM_UNAVAILABLE";
    static final String ALM_AUTH = "ALM_AUTH";
    static final String ALM_REJECTED = "ALM_REJECTED";
    static final String ALM_TARGET_GONE = "ALM_TARGET_GONE";
    static final String ALM_TOO_LARGE = "ALM_TOO_LARGE";
    static final String ALM_INTEGRITY = "ALM_INTEGRITY";
    static final String SIZE_MISMATCH = "ATTACHMENT_SIZE_MISMATCH";
    static final String STAGING_FULL = "STAGING_FULL";
    static final String ORG_REJECTED = "ORG_REJECTED";
    static final String SECRET = "SECRET_UNREADABLE";
    static final String INTERNAL = "INTERNAL_ERROR";

    private static final Map<String, String> TEXT = Map.ofEntries(
            Map.entry(UNAVAILABLE, "원본 Jira에 연결할 수 없습니다"),
            Map.entry(THROTTLED, "원본 Jira가 요청 속도를 제한하고 있습니다"),
            Map.entry(AUTH, "원본 Jira가 로그인 정보를 거부했습니다 — 토큰이 만료됐거나 잘못됐습니다"),
            Map.entry(FORBIDDEN, "원본 Jira에서 볼 권한이 없습니다"),
            Map.entry(NOT_FOUND, "원본 Jira에서 찾을 수 없습니다 — 지워졌거나 이 계정이 볼 수 없습니다"),
            Map.entry(REDIRECT_REFUSED, "원본 Jira가 다른 주소로 보냈습니다 — 로그인 화면(SSO)이거나 주소가 다릅니다"),
            Map.entry(INVALID_RESPONSE, "원본 Jira의 응답을 읽을 수 없습니다"),
            Map.entry(BAD_REQUEST, "원본 Jira가 요청을 거부했습니다"),
            Map.entry(RESPONSE_TOO_LARGE, "원본 Jira의 응답이 너무 큽니다"),
            Map.entry(VALUE_UNMAPPED, "짝짓지 않은 값이 있습니다"),
            Map.entry(KEY_CONFLICT, "대상 프로젝트에 같은 번호의 이슈가 이미 있습니다"),
            Map.entry(ALM_UNAVAILABLE, "WorkTrack에 연결할 수 없습니다"),
            Map.entry(ALM_AUTH, "WorkTrack이 이관 엔진의 내부 토큰을 거부했습니다 — ALM_IMPORT_TOKEN 설정을 확인하세요"),
            Map.entry(ALM_REJECTED, "WorkTrack이 값을 거부했습니다"),
            Map.entry(ALM_TARGET_GONE, "대상 프로젝트를 쓸 수 없습니다 — 지워졌거나 보관됐습니다"),
            Map.entry(ALM_TOO_LARGE, "첨부가 이관 상한을 넘습니다"),
            Map.entry(ALM_INTEGRITY, "첨부 내용이 전송 중에 달라졌습니다"),
            Map.entry(SIZE_MISMATCH, "받은 첨부 크기가 원본이 알려 준 크기와 다릅니다"),
            Map.entry(STAGING_FULL, "이관 임시 저장 공간이 가득 찼습니다"),
            Map.entry(ORG_REJECTED, "구성원 서비스가 이관 엔진의 요청을 거부했습니다 — 서비스 간 토큰(PLATFORM_GRPC_TOKEN) 설정을 확인하세요"),
            Map.entry(SECRET, "저장된 원본 토큰을 읽을 수 없습니다 — 토큰을 다시 입력하세요"),
            Map.entry(INTERNAL, "이관 엔진 내부 오류입니다"));

    private JiraCodes() {
    }

    static String text(String code) {
        return code == null ? null : TEXT.getOrDefault(code, code);
    }
}
