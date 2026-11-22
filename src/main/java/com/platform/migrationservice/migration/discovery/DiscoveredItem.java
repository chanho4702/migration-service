package com.platform.migrationservice.migration.discovery;

/**
 * 발견기가 원장에 넣는 문서 한 건. 같은 externalObjectId는 잡 안에서 한 항목이다(source_key 멱등).
 *
 * @param externalObjectId 원본 객체 id(공급자 고유). 512자 이내
 * @param sourceVersion    원본 버전(DC 버전 번호, 노션 last_edited_time, 아카이브 버전 등). 100자 이내, 선택
 * @param sourceChecksum   원본 상태 지문(소문자 SHA-256). 버전이 바뀌면 값이 달라야 한다
 * @param payloadRef       공급자가 해석하는 참조(예: {@code dc:content/123}, {@code archive:page/123})
 * @param parentExternalId 원본 부모 id. 모르면 null
 * @param siblingOrder     같은 부모 아래 순서. 모르면 null
 */
public record DiscoveredItem(String externalObjectId, String sourceVersion, String sourceChecksum,
                             String payloadRef, String parentExternalId, Integer siblingOrder) {
}
