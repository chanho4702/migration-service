package com.platform.migrationservice.migration.notion;

import java.util.Optional;

/**
 * 본문에 남기는 노션 페이지 임시 참조 — {@code notion-page:<uuid>}.
 *
 * <p>컨플루언스의 {@code dc-page:}와 같은 역할이다(DcPageReference). 대상 페이지가 위키에 아직 없거나
 * 제목이 겹칠 수 있어서, 정규화 시점에는 id로만 가리키고 링크 정리 단계(W5)가 object map으로
 * 위키 문서 링크로 바꾼다. 끝내 못 찾으면 원본 노션 URL({@link #notionUrl})로 되돌린다.</p>
 *
 * <p>wiki-front Link 확장이 이 스킴을 허용해야 편집기 왕복에서 살아남는다 — 링크 정리 전 문서를
 * 편집기로 열 일은 없지만, 정리 실패분이 남을 수 있어 W5와 함께 프론트 허용 목록에 올린다.</p>
 */
public final class NotionPageReference {

    public static final String TEMP_SCHEME = "notion-page:";

    private NotionPageReference() {
    }

    public static String tempTarget(String pageId) {
        return TEMP_SCHEME + pageId;
    }

    public static Optional<String> parseTemp(String target) {
        if (target == null || !target.startsWith(TEMP_SCHEME)) {
            return Optional.empty();
        }
        String id = target.substring(TEMP_SCHEME.length());
        return id.isBlank() ? Optional.empty() : Optional.of(id);
    }

    /** 원본으로 되돌릴 때의 URL. 노션은 대시 없는 id로 페이지를 연다. */
    public static String notionUrl(String pageId) {
        return "https://www.notion.so/" + pageId.replace("-", "");
    }
}
