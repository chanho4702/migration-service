package com.platform.migrationservice.migration.notion.export;

/**
 * 노션 내보내기 아카이브를 열거나 훑다가 <b>잡을 시작하면 안 되는</b> 사유.
 *
 * <p>일부만 옮기는 것보다 시작 전에 막는 편이 낫다(기획 W0 "모르는 원본은 시작 전에 차단") —
 * 이 코드들은 엔진이 잡 생성/발견 단계에서 받아 관리자에게 그대로 보여 준다.</p>
 */
public enum NotionExportErrorCode {
    /** Markdown &amp; CSV 내보내기. W7은 HTML만 받는다(결정 D-08). */
    UNSUPPORTED_EXPORT_FORMAT("지원하지 않는 내보내기 포맷입니다(Markdown & CSV). 노션에서 HTML로 다시 내보내 주세요."),
    /** 바깥 zip 안에 파트 zip이 들어 있다. 안쪽 zip을 2TB째 다시 풀 수는 없다. */
    NESTED_ARCHIVE("내보내기 zip 안에 다른 zip이 들어 있습니다. 바깥 zip을 풀어 안쪽 파트 파일들을 원본으로 지정해 주세요."),
    /** 노션 페이지(.html)가 하나도 없다. */
    NOT_A_NOTION_EXPORT("노션 HTML 내보내기로 보이지 않습니다(페이지 파일이 없습니다)."),
    /** zip 구조가 깨졌다(EOCD·중앙 디렉터리·로컬 헤더). */
    ARCHIVE_CORRUPT("내보내기 파일이 손상되었습니다. 다시 내려받아 주세요."),
    /** 여러 디스크로 쪼갠 zip(.z01…)·암호화 엔트리처럼 우리가 읽지 않는 형식. */
    ARCHIVE_UNSUPPORTED("지원하지 않는 zip 형식입니다(분할 디스크 또는 암호화)."),
    /** 엔트리 이름이 루트 밖·절대경로·NUL을 가리킨다. */
    ARCHIVE_UNSAFE_PATH("내보내기 파일에 안전하지 않은 경로가 들어 있어 거부했습니다."),
    /** 압축 폭탄 가드(엔트리 수·압축률·총량·선언 크기 초과). */
    ARCHIVE_LIMIT_EXCEEDED("내보내기 파일이 허용 한도를 넘었습니다(엔트리 수·압축률·총 크기)."),
    /** 파트 매니페스트(크기·sha256)와 실제 파일이 다르다. */
    PART_MISMATCH("내보내기 파트 파일이 매니페스트와 다릅니다(크기 또는 체크섬).");

    private final String message;

    NotionExportErrorCode(String message) {
        this.message = message;
    }

    /** 사용자에게 그대로 노출되는 한국어 문장(`{"error"}` 계약). */
    public String message() {
        return message;
    }
}
