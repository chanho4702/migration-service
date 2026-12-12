package com.platform.migrationservice.jira;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 원본 값(상태·타입·우선순위·해결·링크 종류)에 우리 값을 추천한다. 이름이나 id가 같을 때만 exact이고,
 * exact만 자동으로 짝짓는다. 나머지는 관리자가 확인해야 실행된다.
 */
final class JiraValueMatcher {

    /** 옮기지 않기로 정한 값(해결·링크 종류만). */
    static final String SKIP = "-";
    /** 우선순위가 없는 이슈를 위한 자리. */
    static final String NONE = "(none)";

    record Option(String id, String name, String hint) {
    }

    record Suggestion(String target, String name, boolean exact) {
    }

    private static final List<Set<String>> TYPES = List.of(
            Set.of("task", "작업"), Set.of("story", "userstory", "스토리"), Set.of("bug", "defect", "버그"),
            Set.of("epic", "에픽"), Set.of("subtask", "하위작업"));
    private static final List<Set<String>> PRIORITIES = List.of(
            Set.of("highest", "blocker", "critical", "urgent", "가장높음", "매우높음", "긴급"),
            Set.of("high", "major", "높음"), Set.of("medium", "normal", "중간", "보통"),
            Set.of("low", "minor", "낮음"), Set.of("lowest", "trivial", "가장낮음", "매우낮음"));
    private static final Map<String, Set<String>> RESOLUTIONS = Map.of(
            "DONE", Set.of("done", "fixed", "resolved", "complete", "completed", "완료", "해결", "해결됨", "수정됨"),
            "WONT_DO", Set.of("wontdo", "wontfix", "declined", "invalid", "notabug", "안함", "하지않음", "거절됨"),
            "DUPLICATE", Set.of("duplicate", "중복"),
            "CANNOT_REPRODUCE", Set.of("cannotreproduce", "재현불가", "재현할수없음"));
    private static final List<Set<String>> LINKS = List.of(
            Set.of("blocks", "block", "차단"), Set.of("relates", "relate", "related", "관련"),
            Set.of("duplicates", "duplicate", "중복"), Set.of("clones", "cloners", "clone", "복제"),
            Set.of("causes", "problem/incident", "cause", "원인"));

    private JiraValueMatcher() {
    }

    static List<Option> options(String kind, AlmImportClient.ProjectInfo info) {
        return switch (kind) {
            case "TYPE" -> info.types().stream().map(t -> new Option(t.id(), t.name(), null)).toList();
            case "STATUS" -> info.statuses().stream().map(s -> new Option(s.id(), s.name(), s.kind())).toList();
            case "PRIORITY" -> info.priorities().stream().map(p -> new Option(p.id(), p.name(), null)).toList();
            case "LINK_TYPE" -> info.linkTypes().stream()
                    .map(l -> new Option(l.id(), l.name(), l.outward() + " / " + l.inward())).toList();
            case "RESOLUTION" -> info.resolutions().stream().map(r -> new Option(r, resolutionName(r), null)).toList();
            default -> List.of();
        };
    }

    static boolean skippable(String kind) {
        return kind.equals("RESOLUTION") || kind.equals("LINK_TYPE");
    }

    static Suggestion suggest(JiraImportStore.Value value, AlmImportClient.ProjectInfo info) {
        List<Option> options = options(value.kind(), info);
        String name = normal(value.name());
        for (Option o : options) {
            if (name.equals(normal(o.name())) || name.equals(normal(o.id()))) {
                return new Suggestion(o.id(), o.name(), true);
            }
        }
        Option similar = switch (value.kind()) {
            case "TYPE" -> "subtask".equals(value.detail()) ? synonym(TYPES, "subtask", options) : synonym(TYPES, name, options);
            case "PRIORITY" -> synonym(PRIORITIES, value.sourceId().equals(NONE) ? "medium" : name, options);
            case "LINK_TYPE" -> synonym(LINKS, name, options);
            case "RESOLUTION" -> options.stream().filter(o -> RESOLUTIONS.getOrDefault(o.id(), Set.of()).contains(name))
                    .findFirst().orElse(null);
            case "STATUS" -> status(value.detail(), options);
            default -> null;
        };
        return similar == null ? null : new Suggestion(similar.id(), similar.name(), false);
    }

    /** 이름이 다르면 상태의 큰 갈래(할 일·진행·완료)로 고른다. */
    private static Option status(String category, List<Option> options) {
        String kind = category == null ? "" : switch (category) {
            case "new", "undefined" -> "new";
            case "indeterminate" -> "active";
            case "done" -> "complete";
            default -> "";
        };
        return options.stream().filter(o -> kind.equals(o.hint())).findFirst().orElse(null);
    }

    private static Option synonym(List<Set<String>> groups, String name, List<Option> options) {
        for (Set<String> group : groups) {
            if (group.contains(name)) {
                return options.stream().filter(o -> group.contains(normal(o.name())) || group.contains(normal(o.id())))
                        .findFirst().orElse(null);
            }
        }
        return null;
    }

    private static String normal(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[\\s_'’-]+", "");
    }

    private static String resolutionName(String id) {
        return switch (id) {
            case "DONE" -> "완료";
            case "WONT_DO" -> "하지 않음";
            case "DUPLICATE" -> "중복";
            case "CANNOT_REPRODUCE" -> "재현 불가";
            default -> id;
        };
    }

    static String kindName(String kind) {
        return switch (kind) {
            case "TYPE" -> "이슈 타입";
            case "STATUS" -> "상태";
            case "PRIORITY" -> "우선순위";
            case "RESOLUTION" -> "해결";
            case "LINK_TYPE" -> "링크 종류";
            default -> "사람";
        };
    }

    static Map<String, List<Option>> allOptions(AlmImportClient.ProjectInfo info) {
        Map<String, List<Option>> all = new LinkedHashMap<>();
        for (String kind : List.of("TYPE", "STATUS", "PRIORITY", "RESOLUTION", "LINK_TYPE")) {
            all.put(kind, new ArrayList<>(options(kind, info)));
        }
        return all;
    }
}
