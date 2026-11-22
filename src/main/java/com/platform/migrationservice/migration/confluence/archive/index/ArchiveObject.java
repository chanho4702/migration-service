package com.platform.migrationservice.migration.confluence.archive.index;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * entities.xml의 `<object class=".." package="..">` 하나를 가볍게 눕힌 것.
 *
 * - 스칼라 속성은 text, 다른 객체를 가리키는 속성(`<property name="space" class="Space"><id name="id">5</id></property>`)은
 *   ref(class, id)로 담는다.
 * - `<collection>`은 담지 않는다 — 관계는 전부 자식 쪽의 역참조 속성(BodyContent.content, Attachment.containerContent,
 *   ContentPermission.owningSet …)으로 복원할 수 있고, 컬렉션까지 담으면 색인이 두 배가 된다.
 * - 모르는 속성도 버리지 않고 담는다(플러그인 확장 값 보존 — Codex §3.3).
 */
public record ArchiveObject(String className, String id, Map<String, Value> properties) {

    public ArchiveObject {
        properties = properties == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(properties));
    }

    /** text 또는 ref 중 하나. 빈 요소(`<property name="x"/>`)는 text가 빈 문자열이다. */
    public record Value(String text, String refClass, String refId) {

        public static Value text(String text) {
            return new Value(text, null, null);
        }

        public static Value ref(String refClass, String refId) {
            return new Value(null, refClass, refId);
        }

        public boolean isRef() {
            return refId != null;
        }
    }

    /** 첫 번째로 값이 있는 스칼라 속성(버전마다 이름이 다른 경우 여러 이름을 준다). */
    public String text(String... names) {
        for (String name : names) {
            Value v = properties.get(name);
            if (v != null && !v.isRef() && v.text() != null) {
                return v.text();
            }
        }
        return null;
    }

    public String textOr(String fallback, String... names) {
        String v = text(names);
        return v == null ? fallback : v;
    }

    /** 첫 번째로 존재하는 참조 속성의 대상 id. */
    public Optional<String> refId(String... names) {
        for (String name : names) {
            Value v = properties.get(name);
            if (v != null && v.isRef()) {
                return Optional.of(v.refId());
            }
        }
        return Optional.empty();
    }

    /**
     * 참조 속성 또는 같은 뜻의 스칼라 id 속성(옛 형식 `originalVersionId` 같은 것) — 둘 중 먼저 있는 값.
     */
    public Optional<String> refOrScalar(String refName, String scalarName) {
        Optional<String> ref = refId(refName);
        if (ref.isPresent()) {
            return ref;
        }
        String scalar = text(scalarName);
        return scalar == null || scalar.isBlank() ? Optional.empty() : Optional.of(scalar.trim());
    }

    public String refClass(String name) {
        Value v = properties.get(name);
        return v == null ? null : v.refClass();
    }

    public long longValue(String name, long fallback) {
        String v = text(name);
        if (v == null || v.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
