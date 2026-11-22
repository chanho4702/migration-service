package com.platform.migrationservice.migration.dto;

import java.util.List;
import java.util.Map;

/**
 * 점검 결과. blocked면 잡을 만들 수 없다(BLOCK 항목이 하나라도 있다). message는 화면에 그대로 보인다.
 */
public record MigrationPreflightResponse(boolean blocked, List<Check> checks, Fingerprint fingerprint) {

    public enum Level { OK, INFO, WARN, BLOCK }

    public record Check(String code, Level level, String message) {
    }

    public record Fingerprint(String provider, String format, boolean supported, String reason,
                              Map<String, String> details) {
    }
}
