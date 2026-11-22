package com.platform.migrationservice.migration.notion.export.html;

import com.platform.migrationservice.migration.normalization.ResolvedMigrationAsset;
import com.platform.migrationservice.migration.notion.export.NotionExportPageRef;

import java.time.Instant;
import java.util.Map;

/**
 * HTML 페이지 하나를 IR로 바꾸는 데 필요한 바깥 정보.
 *
 * @param sourceInstanceId     원본 워크스페이스 식별자 — 노션 API 잡과 <b>같은 값</b>이어야 object map이 공유된다
 * @param page                 발견 단계의 페이지 정보(경로·id 후보·좌표)
 * @param capturedAt           원본을 읽은 시각(아카이브라면 내보내기 생성 시각이 가장 정확하다)
 * @param sourceChecksum       원본 HTML sha256(엔진 페이로드 저장소가 계산)
 * @param payloadRef           페이로드 저장소 참조
 * @param links                상대 링크 → 페이지 id
 * @param resolvedAssetsByPath 전송을 마친 첨부(아카이브 경로 키)
 */
public record NotionHtmlNormalizationRequest(
        String sourceInstanceId,
        NotionExportPageRef page,
        Instant capturedAt,
        String sourceChecksum,
        String payloadRef,
        NotionExportLinkResolver links,
        Map<String, ResolvedMigrationAsset> resolvedAssetsByPath) {

    public NotionHtmlNormalizationRequest {
        links = links == null ? NotionExportLinkResolver.none() : links;
        resolvedAssetsByPath = resolvedAssetsByPath == null ? Map.of() : Map.copyOf(resolvedAssetsByPath);
    }
}
