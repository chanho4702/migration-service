package com.platform.migrationservice.migration.notion.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.notion.NotionPageSnapshotNormalizer;

import java.util.ArrayList;
import java.util.List;

/**
 * 스냅샷을 힙에 쌓는 기본 구현. 페이지 하나 분량이고 블록 수는 정규화기 상한(10만)이 막는다.
 * 쌓는 동안 파일 블록의 위치(locator)도 모은다 — 파일 URL은 1시간 뒤 만료되므로 URL이 아니라
 * 위치를 원장에 싣는다(Codex §3.1).
 */
public final class InMemoryNotionSnapshot implements NotionSnapshotSink {

    private final ObjectMapper objectMapper;
    private final ObjectNode snapshot;
    private final List<NotionFileLocator> files = new ArrayList<>();
    private String pageId;

    public InMemoryNotionSnapshot(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.snapshot = objectMapper.createObjectNode();
        snapshot.put("snapshotVersion", NotionPageSnapshotNormalizer.SNAPSHOT_VERSION);
        snapshot.put("notionApiVersion", NotionPageSnapshotNormalizer.NOTION_API_VERSION);
        snapshot.putObject("blockChildren");
    }

    @Override
    public void page(JsonNode page) {
        snapshot.set("page", page);
        pageId = page.path("id").asText(null);
        files.addAll(NotionFileLocator.fromPageProperties(page));
    }

    @Override
    public void children(String parentId, JsonNode response) {
        ((ObjectNode) snapshot.get("blockChildren")).withArray(parentId).add(response);
        for (JsonNode block : response.path("results")) {
            NotionFileLocator.fromBlock(pageId, block).ifPresent(files::add);
        }
    }

    /**
     * 저장해 둔 부분 스냅샷에서 다시 시작한다(EXTRACT가 체크포인트마다 페이로드에 쓴 값). 파일 위치는
     * 응답을 다시 훑어 복원한다.
     */
    public static InMemoryNotionSnapshot resume(ObjectMapper objectMapper, JsonNode saved) {
        InMemoryNotionSnapshot snapshot = new InMemoryNotionSnapshot(objectMapper);
        if (saved.hasNonNull("page")) {
            snapshot.page(saved.get("page"));
        }
        saved.path("blockChildren").fields().forEachRemaining(entry ->
                entry.getValue().forEach(response -> snapshot.children(entry.getKey(), response)));
        return snapshot;
    }

    /** 정규화기 입력 — {@code snapshotVersion/notionApiVersion/page/blockChildren}. */
    public JsonNode snapshot() {
        return snapshot;
    }

    /** 전송해야 할 노션 호스팅 파일의 위치들(외부 URL 파일은 빠진다). */
    public List<NotionFileLocator> fileLocators() {
        return List.copyOf(files);
    }

    ObjectMapper objectMapper() {
        return objectMapper;
    }
}
