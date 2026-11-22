package com.platform.migrationservice.migration.notion.api;

import java.util.List;

/**
 * 블록 트리 수집 체크포인트 — Jackson으로 그대로 직렬화해 원장(페이지 항목의 단계 상태)에 싣는다.
 * 크기는 "아직 안 끝난 부모 수"에 비례하고 블록 수와는 무관하다.
 *
 * @param pageId     루트 페이지 id
 * @param pageLoaded 페이지 객체를 이미 받았는가
 * @param queue      남은 일 — (블록 id, 다음 커서 또는 null, 깊이). 앞에서부터 처리
 * @param blocks     지금까지 받은 블록 수(상한 검사)
 * @param requests   지금까지 보낸 요청 수(관측)
 */
public record NotionCrawlState(String pageId, boolean pageLoaded, List<Pending> queue, long blocks, long requests) {

    public NotionCrawlState {
        queue = queue == null ? List.of() : List.copyOf(queue);
    }

    public boolean done() {
        return pageLoaded && queue.isEmpty();
    }

    public record Pending(String blockId, String cursor, int depth) {
    }
}
