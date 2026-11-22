package com.platform.migrationservice.migration.confluence.archive;

import com.platform.migrationservice.migration.model.MigrationIssueSeverity;
import com.platform.migrationservice.migration.worker.MigrationStageIssue;

/** 아카이브 경로가 남기는 손실·경고 한 건. 원본 본문이 아니라 코드와 위치만 담는다. */
public record ArchiveIssue(MigrationIssueSeverity severity, String code, String ref) {

    public static ArchiveIssue warning(String code, String ref) {
        return new ArchiveIssue(MigrationIssueSeverity.WARNING, code, ref);
    }

    public static ArchiveIssue error(String code, String ref) {
        return new ArchiveIssue(MigrationIssueSeverity.ERROR, code, ref);
    }

    public static ArchiveIssue info(String code, String ref) {
        return new ArchiveIssue(MigrationIssueSeverity.INFO, code, ref);
    }

    public MigrationStageIssue toStageIssue() {
        return new MigrationStageIssue(severity, code, ref == null || ref.isBlank() ? "archive" : ref);
    }
}
