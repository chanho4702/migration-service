package com.platform.migrationservice.migration.notion.api;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;

/**
 * 페이지 블록 트리를 <b>재귀 호출 없이</b> 큐로 수집한다. 한 번에 {@code maxRequests}만큼만 일하고
 * 체크포인트를 돌려준다 — 원장 lease 안에서 끊어 일하고, 프로세스가 죽어도 마지막 체크포인트부터 잇는다.
 *
 * <p>노션 블록 children 조회는 한 단계·최대 100개씩이다(get-block-children). {@code has_children}인
 * 블록마다 다시 부른다. 단, {@code child_page}·{@code child_database}의 자식은 <b>다른 페이지</b>라
 * 따라 들어가지 않는다 — 그 페이지는 원장의 자기 항목이 따로 수집한다.</p>
 *
 * <p>같은 부모의 다음 커서는 큐 맨 앞에 넣는다. 그래야 부모별 응답이 순서대로 쌓여 정규화기의
 * 페이지네이션 검사({@code has_more}/{@code next_cursor})를 그대로 통과한다.</p>
 */
public final class NotionBlockTreeCrawler {

    public static final int MAX_DEPTH = 128;
    public static final long MAX_BLOCKS = 100_000;
    private static final Set<String> SEPARATE_PAGES = Set.of("child_page", "child_database");

    private final NotionApiClient client;

    public NotionBlockTreeCrawler(NotionApiClient client) {
        this.client = client;
    }

    public static NotionCrawlState start(String pageId) {
        return new NotionCrawlState(NotionApiClient.id(pageId), false,
                List.of(new NotionCrawlState.Pending(NotionApiClient.id(pageId), null, 0)), 0, 0);
    }

    /**
     * 최대 {@code maxRequests}번 요청하고 다음 체크포인트를 돌려준다. 끝나면 {@link NotionCrawlState#done()}.
     * 실패({@link NotionApiException})는 그대로 던진다 — 호출자는 직전 체크포인트를 유지한 채 재시도한다
     * (이미 sink에 들어간 응답은 같은 체크포인트로 다시 받으면 중복되므로, 영속 sink는 체크포인트와
     * 같은 트랜잭션·같은 파일 커밋 지점으로 묶는다).
     */
    public NotionCrawlState step(NotionCrawlState state, NotionSnapshotSink sink, int maxRequests) {
        if (maxRequests <= 0) {
            throw new IllegalArgumentException("maxRequests must be positive");
        }
        boolean pageLoaded = state.pageLoaded();
        Deque<NotionCrawlState.Pending> queue = new ArrayDeque<>(state.queue());
        long blocks = state.blocks();
        long requests = state.requests();
        int budget = maxRequests;

        if (!pageLoaded) {
            sink.page(client.retrievePage(state.pageId()));
            pageLoaded = true;
            requests++;
            budget--;
        }
        while (budget > 0 && !queue.isEmpty()) {
            NotionCrawlState.Pending pending = queue.removeFirst();
            JsonNode response = client.listBlockChildren(pending.blockId(), pending.cursor());
            requests++;
            budget--;
            sink.children(pending.blockId(), response);

            List<NotionCrawlState.Pending> descendants = new ArrayList<>();
            for (JsonNode block : response.path("results")) {
                blocks++;
                if (blocks > MAX_BLOCKS) {
                    throw new NotionApiException(NotionApiException.Kind.REJECTED, 0, "too_many_blocks", null,
                            "page exceeds " + MAX_BLOCKS + " blocks", null);
                }
                String type = block.path("type").asText("");
                if (block.path("has_children").asBoolean(false) && !SEPARATE_PAGES.contains(type)) {
                    if (pending.depth() + 1 > MAX_DEPTH) {
                        throw new NotionApiException(NotionApiException.Kind.REJECTED, 0, "too_deep", null,
                                "block tree deeper than " + MAX_DEPTH, null);
                    }
                    descendants.add(new NotionCrawlState.Pending(block.path("id").asText(), null, pending.depth() + 1));
                }
            }
            // 자식들은 뒤에(BFS), 같은 부모의 다음 페이지는 맨 앞에
            descendants.forEach(queue::addLast);
            if (response.path("has_more").asBoolean(false)) {
                String next = response.path("next_cursor").asText("");
                if (next.isBlank()) {
                    throw new NotionApiException(NotionApiException.Kind.REJECTED, 0, "missing_cursor", null,
                            "has_more without next_cursor", null);
                }
                queue.addFirst(new NotionCrawlState.Pending(pending.blockId(), next, pending.depth()));
            }
        }
        return new NotionCrawlState(state.pageId(), pageLoaded, new ArrayList<>(queue), blocks, requests);
    }
}
