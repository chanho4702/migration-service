package com.platform.migrationservice.migration.discovery;

/**
 * 발견기(또는 EXTRACT 단계)가 원장에 넣는 첨부 한 건(W2가 전송한다).
 *
 * @param pageExternalId 소속 문서의 원본 id — 같은 잡에 그 문서 항목이 먼저 있어야 한다
 * @param blobKey        첨부를 잡 안에서 유일하게 가리키는 원본 키(예: {@code attachment/456/v3})
 * @param locatorJson    공급자가 해석하는 원본 위치(JSON). 만료되는 URL을 넣지 않는다(노션은 block/property locator)
 * @param filename       위키에 보일 파일명
 * @param mediaType      선택
 * @param declaredSize   원본이 알려 준 크기(바이트). 모르면 null
 * @param declaredSha256 원본이 알려 준 SHA-256(소문자). 모르면 null
 * @param sourceVersion  원본 첨부 버전. 선택
 */
public record DiscoveredBlob(String pageExternalId, String blobKey, String locatorJson, String filename,
                             String mediaType, Long declaredSize, String declaredSha256, String sourceVersion) {
}
