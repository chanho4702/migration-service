package com.platform.migrationservice.migration.model;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 잡 옵션(job.options_json). 값이 없으면 기본값이다. 비밀은 담지 않는다.
 */
public record MigrationJobOptions(
        int historyVersions,
        String attachmentVersions,
        boolean deferIndexing,
        String propagateDeletes,
        boolean forgetCredentials,
        Double sourceRateLimit) {

    private static final ObjectMapper JSON = new ObjectMapper();

    public static MigrationJobOptions defaults() {
        return new MigrationJobOptions(10, "LATEST", true, "REPORT", true, null);
    }

    public static MigrationJobOptions parse(String json) {
        if (json == null || json.isBlank()) {
            return defaults();
        }
        try {
            return JSON.readValue(json, MigrationJobOptions.class);
        } catch (Exception e) {
            return defaults();
        }
    }

    public String toJson() {
        try {
            return JSON.writeValueAsString(this);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
