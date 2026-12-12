package com.platform.migrationservice.jira;

import com.fasterxml.jackson.databind.JsonNode;
import com.platform.migrationservice.migration.confluence.restriction.MigrationPrincipalResolver;
import com.platform.migrationservice.migration.confluence.restriction.MigrationPrincipalResolver.SourceUser;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 원본 사람 → 우리 구성원. 이메일이 같으면 자동으로 짝짓고, 이메일이 안 보이면 이름으로 찾은 사람을 후보로만 남긴다 —
 * 이름이 같은 다른 사람에게 글이 붙지 않게 관리자가 고른다.
 */
@Component
@RequiredArgsConstructor
class JiraPeople {

    static final int BATCH = 100;

    private final JiraImportStore store;
    private final MigrationPrincipalResolver resolver;
    private final JiraMemberDirectory directory;

    /** id 0은 짝짓지 못한 사람 — 이름만 남는다. */
    record Person(long id, String name) {
        static final Person UNKNOWN = new Person(0, "알 수 없음");

        Long idOrNull() {
            return id == 0 ? null : id;
        }
    }

    /** 원본 사람 노드를 목록 한 줄로. 사람이 없거나 식별할 값이 없으면 null. */
    static JiraImportStore.Value value(JsonNode user) {
        if (user == null || !user.isObject()) {
            return null;
        }
        // DC 멘션은 사용자 이름(name)으로 온다 — 같은 값으로 묶이게 key보다 name을 먼저 쓴다
        String id = firstText(user, "accountId", "name", "key");
        if (id == null) {
            return null;
        }
        String name = firstText(user, "displayName", "name", "accountId");
        return new JiraImportStore.Value("USER", id, name, JiraClient.text(user, "emailAddress"),
                JiraClient.text(user, "name"), 1, null, null, null, false);
    }

    /** 아직 찾아보지 않은 사람을 모두 찾는다. 끝나면 false. */
    boolean lookUpNext(long jobId) {
        List<JiraImportStore.Value> todo = store.usersToLookUp(jobId, BATCH);
        lookUp(jobId, todo);
        return todo.size() == BATCH;
    }

    private void lookUp(long jobId, List<JiraImportStore.Value> todo) {
        if (todo.isEmpty()) {
            return;
        }
        Map<String, SourceUser> byEmail = new LinkedHashMap<>();
        Map<String, List<SourceUser>> byName = new LinkedHashMap<>();
        List<SourceUser> all = new ArrayList<>();
        for (JiraImportStore.Value v : todo) {
            if (v.detail() != null) {
                byEmail.put(v.sourceId(), new SourceUser(v.username(), v.name(), v.detail()));
                all.add(byEmail.get(v.sourceId()));
            }
            List<SourceUser> names = candidates(v).stream().map(n -> new SourceUser(n, v.name(), null)).toList();
            byName.put(v.sourceId(), names);
            all.addAll(names);
        }
        resolver.warmUp(all, List.of());
        Map<String, Long> matched = new LinkedHashMap<>();
        Map<String, Long> guessed = new LinkedHashMap<>();
        for (JiraImportStore.Value v : todo) {
            SourceUser mail = byEmail.get(v.sourceId());
            if (mail != null) {
                resolver.resolveUser(mail).ifPresent(id -> matched.put(v.sourceId(), id));
            }
            for (SourceUser name : byName.get(v.sourceId())) {
                if (!matched.containsKey(v.sourceId()) && !guessed.containsKey(v.sourceId())) {
                    resolver.resolveUser(name).ifPresent(id -> guessed.put(v.sourceId(), id));
                }
            }
        }
        Set<Long> ids = new HashSet<>(matched.values());
        ids.addAll(guessed.values());
        // AI 직원에게 사람의 글을 붙이지 않는다
        Set<Long> people = new HashSet<>();
        if (!ids.isEmpty()) {
            directory.members(ids).values().stream().filter(JiraMemberDirectory.Member::human).forEach(m -> people.add(m.id()));
        }
        for (JiraImportStore.Value v : todo) {
            Long match = matched.get(v.sourceId());
            Long guess = guessed.get(v.sourceId());
            store.lookedUp(jobId, v.sourceId(), people.contains(match) ? match : null, people.contains(guess) ? guess : null);
        }
    }

    /** 우리 사용자 이름은 이메일 앞부분이다 — 그 모양으로 바꿔 찾아본다. */
    private static Set<String> candidates(JiraImportStore.Value v) {
        Set<String> names = new java.util.LinkedHashSet<>();
        if (v.username() != null) {
            names.add(v.username());
        }
        String[] words = v.name() == null ? new String[0] : v.name().toLowerCase(Locale.ROOT).trim().split("\\s+");
        if (words.length > 1) {
            names.add(String.join(".", words));
            names.add(String.join("", words));
        } else if (words.length == 1 && !words[0].isEmpty()) {
            names.add(words[0]);
        }
        return names;
    }

    /** 이슈 하나를 처리하는 동안 같은 사람을 다시 묻지 않는다. */
    Session session(long jobId) {
        return new Session(jobId);
    }

    final class Session {
        private final long jobId;
        private final Map<String, Person> known = new LinkedHashMap<>();

        private Session(long jobId) {
            this.jobId = jobId;
        }

        Person person(JsonNode user) {
            JiraImportStore.Value value = value(user);
            if (value == null) {
                return Person.UNKNOWN;
            }
            Person cached = known.get(value.sourceId());
            if (cached != null) {
                return cached;
            }
            JiraImportStore.Value stored = store.value(jobId, "USER", value.sourceId()).orElse(null);
            if (stored == null) {
                store.addValue(jobId, value, false);
            }
            if (stored == null || !stored.lookedUp()) {
                lookUp(jobId, List.of(value));
                stored = store.value(jobId, "USER", value.sourceId()).orElse(value);
            }
            Person person = new Person(stored.target() == null ? 0 : Long.parseLong(stored.target()), value.name());
            known.put(value.sourceId(), person);
            return person;
        }

        /** 본문 멘션의 사람. 목록에 없거나 짝짓지 않았으면 null. */
        Long mentioned(String key) {
            Person cached = known.get(key);
            if (cached != null) {
                return cached.idOrNull();
            }
            return store.value(jobId, "USER", key).map(JiraImportStore.Value::target).map(Long::valueOf).orElse(null);
        }
    }

    private static String firstText(JsonNode node, String... names) {
        for (String name : names) {
            String text = JiraClient.text(node, name);
            if (text != null) {
                return text;
            }
        }
        return null;
    }
}
