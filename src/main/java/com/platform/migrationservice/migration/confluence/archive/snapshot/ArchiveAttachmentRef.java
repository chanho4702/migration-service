package com.platform.migrationservice.migration.confluence.archive.snapshot;

/**
 * 첨부 한 버전의 메타데이터와 아카이브 안 위치 단서. 바이트는 {@link ArchiveAttachmentLocator}로 연다.
 *
 * @param pageId               담긴 문서 id(경로의 첫 세그먼트)
 * @param attachmentId         이 버전 객체의 id
 * @param originalAttachmentId 현재본 첨부 id(이 버전이 현재본이면 attachmentId와 같다). 내보내기 경로는 이 id를 쓴다
 * @param version              첨부 버전 번호(경로의 마지막 세그먼트)
 * @param fileName             원래 파일 이름 — 경로 leaf가 아니라 entities.xml에서 온다
 * @param mediaType            MIME. 모르면 빈 문자열
 * @param fileSize             메타데이터상 크기. 모르면 -1
 * @param current              현재본인가
 */
public record ArchiveAttachmentRef(String pageId, String attachmentId, String originalAttachmentId, int version,
                                   String fileName, String mediaType, long fileSize, boolean current) {

    /** 원장 source_key 등에 쓸 안정 키. */
    public String key() {
        return "attachment:" + originalAttachmentId + "@" + version;
    }
}
