package com.platform.migrationservice.migration.confluence.archive;

/**
 * 아카이브 읽기 상한. 전부 "악성·손상 아카이브가 노드를 쓰러뜨리지 못하게" 하는 값이고,
 * 정상적인 2TB 백업은 기본값 안에 들어온다.
 *
 * @param maxEntries            zip 엔트리 수 상한(중앙 디렉터리 기준). 2TB·첨부 3천만을 넘는 여유
 * @param maxEntryBytes         엔트리 하나의 풀린 크기 상한(선언·실측 모두)
 * @param maxCompressionRatio   선언 크기/압축 크기 비율 상한 — 이 비율을 넘고 크기가
 *                              {@code ratioFloorBytes}를 넘으면 폭탄으로 본다
 * @param ratioFloorBytes       비율 검사를 시작하는 크기(작은 반복 텍스트는 비율이 높아도 정상이다)
 * @param maxTotalBytes         모든 엔트리의 선언 크기 합 상한
 * @param maxXmlValueChars      entities.xml 속성 값 하나의 상한(본문 한 개). 넘으면 그 값만 버리고 이슈
 * @param maxIssues             스캔 이슈를 몇 건까지 기억할지(나머지는 수만 센다 — 힙 보호)
 */
public record ArchiveLimits(long maxEntries, long maxEntryBytes, long maxCompressionRatio,
                            long ratioFloorBytes, long maxTotalBytes, int maxXmlValueChars,
                            int maxIssues) {

    public static ArchiveLimits defaults() {
        return new ArchiveLimits(
                100_000_000L,
                64L * 1024 * 1024 * 1024,      // 64GB — 단일 첨부 수 GB를 넉넉히 넘는다
                1_000L,
                64L * 1024 * 1024,
                64L * 1024 * 1024 * 1024 * 1024, // 64TB
                64 * 1024 * 1024,               // 문자 6,400만(본문 하나)
                1_000);
    }
}
