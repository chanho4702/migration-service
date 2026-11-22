package com.platform.migrationservice.migration.confluence.archive.snapshot;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoField;

/**
 * entities.xml 날짜(`2020-01-01 10:00:00.000`, 시간대 없음 — 내보낸 서버의 로컬 시각)를 DC REST와 같은
 * ISO-8601(`2020-01-01T01:00:00.000Z`)로 옮긴다. 서버 시간대는 잡 설정으로 받는다(기본 UTC).
 * 읽지 못한 값은 그대로 돌려준다 — 날짜 하나 때문에 문서를 버리지 않는다.
 */
public final class ArchiveDates {

    private static final DateTimeFormatter SOURCE = new DateTimeFormatterBuilder()
            .appendPattern("yyyy-MM-dd HH:mm:ss")
            .optionalStart()
            .appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true)
            .optionalEnd()
            .toFormatter();
    private static final DateTimeFormatter TARGET = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(java.time.ZoneOffset.UTC);

    private ArchiveDates() {
    }

    public static String toIso(String value, ZoneId serverZone) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String v = value.trim();
        try {
            return TARGET.format(LocalDateTime.parse(v, SOURCE).atZone(serverZone).toInstant());
        } catch (DateTimeParseException e) {
            try {
                return TARGET.format(java.time.Instant.parse(v));
            } catch (DateTimeParseException ignored) {
                return v;
            }
        }
    }
}
