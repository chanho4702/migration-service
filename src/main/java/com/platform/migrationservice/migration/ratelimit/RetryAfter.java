package com.platform.migrationservice.migration.ratelimit;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Optional;

/** Retry-After 헤더(초 또는 HTTP-date)를 읽는다. 터무니없는 값은 1시간으로 자른다. */
public final class RetryAfter {

    private static final Duration MAX = Duration.ofHours(1);

    private RetryAfter() {
    }

    public static Duration parse(Optional<String> header, Instant now) {
        if (header == null || header.isEmpty()) {
            return null;
        }
        String value = header.get().trim();
        try {
            long seconds = Long.parseLong(value);
            return clamp(Duration.ofSeconds(Math.max(0, seconds)));
        } catch (NumberFormatException ignored) {
            // HTTP-date로 다시 시도
        }
        try {
            Instant at = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return clamp(at.isAfter(now) ? Duration.between(now, at) : Duration.ZERO);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static Duration clamp(Duration value) {
        return value.compareTo(MAX) > 0 ? MAX : value;
    }
}
