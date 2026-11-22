package com.platform.migrationservice.migration.dto;

import com.platform.migrationservice.migration.model.MigrationIssueSeverity;

import java.time.Instant;
import java.util.List;

/**
 * 이슈 집계(코드별) + 표본(키셋). 표본은 코드당 상한(기본 1,000)까지만 저장된다 — overflow는 표본 없이 센 수다.
 */
public record MigrationIssuesResponse(List<Summary> summary, List<Sample> samples, Long nextAfter) {

    /** total = rows(표본 행) 기준 영향 수 + overflow. occurrences는 표본 행의 발생 합. */
    public record Summary(MigrationIssueSeverity severity, String code, long rows, long occurrences, long overflow,
                          long total) {
    }

    public record Sample(Long id, Long itemId, MigrationIssueSeverity severity, String code, String sourcePath,
                         int occurrences, Instant createdAt) {
    }
}
