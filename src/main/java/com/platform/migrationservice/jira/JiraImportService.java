package com.platform.migrationservice.jira;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.common.error.ConflictException;
import com.platform.common.error.ForbiddenException;
import com.platform.common.error.NotFoundException;
import com.platform.common.error.ServiceUnavailableException;
import com.platform.migrationservice.jira.JiraDtos.JiraCheck;
import com.platform.migrationservice.jira.JiraDtos.JiraConflict;
import com.platform.migrationservice.jira.JiraDtos.JiraCredentialsRequest;
import com.platform.migrationservice.jira.JiraDtos.JiraIssueItem;
import com.platform.migrationservice.jira.JiraDtos.JiraIssuePage;
import com.platform.migrationservice.jira.JiraDtos.JiraJobCreateRequest;
import com.platform.migrationservice.jira.JiraDtos.JiraJobResponse;
import com.platform.migrationservice.jira.JiraDtos.JiraLogItem;
import com.platform.migrationservice.jira.JiraDtos.JiraLogPage;
import com.platform.migrationservice.jira.JiraDtos.JiraOption;
import com.platform.migrationservice.jira.JiraDtos.JiraOptions;
import com.platform.migrationservice.jira.JiraDtos.JiraPreflightResponse;
import com.platform.migrationservice.jira.JiraDtos.JiraProbeRequest;
import com.platform.migrationservice.jira.JiraDtos.JiraProbeResponse;
import com.platform.migrationservice.jira.JiraDtos.JiraProgress;
import com.platform.migrationservice.jira.JiraDtos.JiraProject;
import com.platform.migrationservice.jira.JiraDtos.JiraReportLine;
import com.platform.migrationservice.jira.JiraDtos.JiraReportResponse;
import com.platform.migrationservice.jira.JiraDtos.JiraRunRequest;
import com.platform.migrationservice.jira.JiraDtos.JiraSource;
import com.platform.migrationservice.jira.JiraDtos.JiraSuggestion;
import com.platform.migrationservice.jira.JiraDtos.JiraTarget;
import com.platform.migrationservice.jira.JiraDtos.JiraValue;
import com.platform.migrationservice.jira.JiraDtos.JiraValueDecision;
import com.platform.migrationservice.jira.JiraDtos.JiraValuesRequest;
import com.platform.migrationservice.jira.JiraDtos.JiraValuesResponse;
import com.platform.migrationservice.migration.secret.MigrationSecretCipher;
import com.platform.migrationservice.migration.staging.StagingVolume;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.permission.PermissionClient;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** 화면이 부르는 Jira 이관 작업 관리. 전부 전역 관리자만 쓸 수 있다 — 대상 프로젝트 권한만으로 남의 사이트를 읽게 하지 않는다. */
@Service
@RequiredArgsConstructor
public class JiraImportService {

    private static final int CONFLICT_SAMPLE = 50;
    private static final Set<String> KINDS = Set.of("TYPE", "STATUS", "PRIORITY", "RESOLUTION", "LINK_TYPE", "USER");
    private static final String SECRET_MISSING =
            "이관 비밀 키(MIGRATION_SECRET_KEY)가 설정되지 않아 원본 자격증명을 저장할 수 없습니다 — 운영자에게 문의하세요";

    private final PermissionClient permissions;
    private final JiraImportStore store;
    private final JiraClient jira;
    private final JiraImportProperties properties;
    private final AlmImportClient alm;
    private final JiraMemberDirectory directory;
    private final MigrationSecretCipher cipher;
    private final StagingVolume staging;
    private final ObjectMapper json;

    // -- 원본 -----------------------------------------------------------

    public JiraProbeResponse probe(long userId, JiraProbeRequest request) {
        requireAdmin(userId);
        JiraCredentials credentials = credentials(request.source());
        return remote(() -> {
            String account = JiraClient.text(jira.myself(credentials), "displayName");
            if (blank(request.projectKey()) == null) {
                return new JiraProbeResponse(account, null, null,
                        jira.projects(credentials).stream().map(JiraImportService::project).toList());
            }
            JiraProject project = project(jira.project(credentials, projectKey(request.projectKey())));
            return new JiraProbeResponse(account, project,
                    jira.count(credentials, "project = \"" + project.key() + "\""), List.of());
        });
    }

    public JiraJobResponse create(long userId, JiraJobCreateRequest request) {
        requireAdmin(userId);
        requireCipher();
        JiraCredentials credentials = credentials(request.source());
        JiraProject project = remote(() -> {
            jira.myself(credentials);
            return project(jira.project(credentials, projectKey(request.projectKey())));
        });
        AlmImportClient.ProjectInfo target = request.targetProjectId() == null ? null : target(request.targetProjectId());
        JiraImportStore.Options defaults = new JiraImportStore.Options(true, true, true, true, false, false);
        String name = blank(request.name()) == null ? project.name() + " 가져오기" : request.name().trim();
        long id = store.create(name.length() > 200 ? name.substring(0, 200) : name, credentials,
                cipher.encrypt(credentials.token()), project.key(), project.id(), project.name(), target,
                request.options() == null ? defaults : request.options().over(defaults), userId);
        return response(job(id));
    }

    public List<JiraJobResponse> list(long userId) {
        requireAdmin(userId);
        return store.jobs().stream().map(this::response).toList();
    }

    public JiraJobResponse get(long userId, long id) {
        return response(adminJob(userId, id));
    }

    /** 작업 기록만 지운다. 이미 옮긴 이슈는 WorkTrack에 그대로 남는다. */
    public void delete(long userId, long id) {
        adminJob(userId, id);
        if (!store.delete(id)) {
            throw new ConflictException("진행 중인 작업은 지울 수 없습니다 — 먼저 멈추거나 취소하세요");
        }
    }

    public JiraJobResponse replaceCredentials(long userId, long id, JiraCredentialsRequest request) {
        JiraImportStore.Job job = adminJob(userId, id);
        requireIdle(job);
        requireCipher();
        JiraCredentials credentials = new JiraCredentials(job.kind(), job.baseUrl(),
                blank(request.email()) == null ? job.email() : request.email(), request.token())
                .requireTransport(properties.allowHttp());
        JiraProject project = remote(() -> {
            jira.myself(credentials);
            return project(jira.project(credentials, job.projectKey()));
        });
        // 주소는 같은데 다른 사이트로 바뀌었다면 원본 id가 달라 이미 옮긴 것과 섞인다
        if (!project.id().equals(job.sourceProjectId())) {
            throw new ConflictException("원본 프로젝트가 처음과 다릅니다 — 새 작업을 만드세요");
        }
        requireChanged(store.setCredentials(id, credentials.email(), cipher.encrypt(credentials.token())));
        return response(job(id));
    }

    public JiraJobResponse setOptions(long userId, long id, JiraOptions request) {
        JiraImportStore.Job job = adminJob(userId, id);
        requireIdle(job);
        requireChanged(store.setOptions(id, request.over(job.options())));
        return response(job(id));
    }

    public JiraJobResponse analyze(long userId, long id) {
        JiraImportStore.Job job = adminJob(userId, id);
        requireToken(job);
        if (!store.startAnalysis(id)) {
            throw new ConflictException(job.runNo() > 0 ? "이미 가져온 작업은 다시 점검하지 않습니다 — 변경분 가져오기를 쓰세요"
                    : "지금은 점검을 시작할 수 없는 상태입니다");
        }
        return response(job(id));
    }

    // -- 대상 -----------------------------------------------------------

    public JiraJobResponse setTarget(long userId, long id, long projectId) {
        JiraImportStore.Job job = adminJob(userId, id);
        requireIdle(job);
        if (job.runNo() > 0 && !Objects.equals(job.targetProjectId(), projectId)) {
            throw new ConflictException("이미 가져온 작업의 대상 프로젝트는 바꿀 수 없습니다 — 새 작업을 만드세요");
        }
        AlmImportClient.ProjectInfo target = target(projectId);
        requireChanged(store.setTarget(job, target));
        matchExact(id, target);
        return response(job(id));
    }

    // -- 짝짓기 ----------------------------------------------------------

    public JiraValuesResponse values(long userId, long id) {
        JiraImportStore.Job job = adminJob(userId, id);
        AlmImportClient.ProjectInfo target = job.targetProjectId() == null ? null : target(job.targetProjectId());
        if (target != null) {
            matchExact(id, target);
        }
        List<JiraImportStore.Value> values = store.values(id);
        Set<Long> ids = values.stream().filter(v -> v.kind().equals("USER"))
                .flatMap(v -> Stream.of(v.target(), v.candidate()).filter(Objects::nonNull))
                .map(Long::valueOf).collect(Collectors.toSet());
        Map<Long, JiraMemberDirectory.Member> members = ids.isEmpty() ? Map.of() : members(ids);
        Map<String, List<JiraOption>> options = new LinkedHashMap<>();
        if (target != null) {
            JiraValueMatcher.allOptions(target).forEach((kind, list) -> options.put(kind,
                    list.stream().map(o -> new JiraOption(o.id(), o.name(), o.hint())).toList()));
        }
        return new JiraValuesResponse(values.stream().map(v -> value(v, target, members)).toList(), options,
                undecided(values, target).size());
    }

    public JiraValuesResponse decide(long userId, long id, JiraValuesRequest request) {
        JiraImportStore.Job job = adminJob(userId, id);
        requireIdle(job);
        if (job.targetProjectId() == null) {
            throw new ConflictException("대상 프로젝트를 먼저 고르세요");
        }
        AlmImportClient.ProjectInfo target = target(job.targetProjectId());
        List<Long> people = new ArrayList<>();
        for (JiraValueDecision d : request.items()) {
            if (!KINDS.contains(d.kind())) {
                throw new IllegalArgumentException("모르는 값 종류입니다: " + d.kind());
            }
            if (store.value(id, d.kind(), d.sourceId()).isEmpty()) {
                throw new IllegalArgumentException("이 작업에 없는 원본 값입니다: " + d.sourceId());
            }
            String chosen = blank(d.target());
            if (chosen == null) {
                continue;
            }
            if (d.kind().equals("USER")) {
                if (!chosen.matches("[1-9]\\d{0,17}")) {
                    throw new IllegalArgumentException("구성원 id가 올바르지 않습니다: " + chosen);
                }
                people.add(Long.valueOf(chosen));
            } else if (!validTarget(d.kind(), chosen, target)) {
                throw new IllegalArgumentException("대상 프로젝트에 없는 " + JiraValueMatcher.kindName(d.kind()) + " 값입니다: " + chosen);
            }
        }
        requireHumans(people);
        // 사람을 비우면 "짝짓지 않음"이라는 결정이다. 다른 값을 비우면 다시 안 정한 상태가 된다
        request.items().forEach(d -> store.decide(id, d.kind(), d.sourceId(), blank(d.target()), "ADMIN"));
        return values(userId, id);
    }

    private Map<Long, JiraMemberDirectory.Member> members(Collection<Long> ids) {
        try {
            return directory.members(ids);
        } catch (MigrationStageException e) {
            // org가 거부한 것은 확인하지 못한 것이다 — 없는 사람으로도, 맞는 사람으로도 치지 않는다
            throw new ForbiddenException(JiraCodes.text(e.getCode()));
        }
    }

    private void requireHumans(List<Long> people) {
        if (people.isEmpty()) {
            return;
        }
        Map<Long, JiraMemberDirectory.Member> members = members(people);
        for (Long person : people) {
            JiraMemberDirectory.Member member = members.get(person);
            if (member == null) {
                throw new IllegalArgumentException("없는 구성원입니다: " + person);
            }
            if (!member.human()) {
                throw new IllegalArgumentException("AI 직원은 사람과 짝지을 수 없습니다: " + member.name());
            }
        }
    }

    /** 이름이 같은 값은 묻지 않고 짝짓는다. 관리자가 정한 값은 대상에서 사라졌을 때만 다시 본다. */
    private void matchExact(long id, AlmImportClient.ProjectInfo target) {
        for (JiraImportStore.Value v : store.values(id)) {
            if (v.kind().equals("USER") || v.target() != null && validTarget(v.kind(), v.target(), target)) {
                continue;
            }
            JiraValueMatcher.Suggestion s = JiraValueMatcher.suggest(v, target);
            if (s != null && s.exact()) {
                store.decide(id, v.kind(), v.sourceId(), s.target(), v.target() == null ? "AUTO" : "ADMIN");
            }
        }
    }

    private static boolean validTarget(String kind, String value, AlmImportClient.ProjectInfo target) {
        return JiraValueMatcher.skippable(kind) && value.equals(JiraValueMatcher.SKIP)
                || JiraValueMatcher.options(kind, target).stream().anyMatch(o -> o.id().equals(value));
    }

    /** 아직 안 정했거나, 대상 프로젝트에서 사라진 값으로 짝지은 것. */
    private static List<JiraImportStore.Value> undecided(List<JiraImportStore.Value> values, AlmImportClient.ProjectInfo target) {
        return values.stream().filter(v -> !v.kind().equals("USER"))
                .filter(v -> v.target() == null || target != null && !validTarget(v.kind(), v.target(), target)).toList();
    }

    private static JiraValue value(JiraImportStore.Value v, AlmImportClient.ProjectInfo target,
                                   Map<Long, JiraMemberDirectory.Member> members) {
        if (v.kind().equals("USER")) {
            JiraMemberDirectory.Member guess = v.candidate() == null ? null : members.get(Long.valueOf(v.candidate()));
            JiraMemberDirectory.Member chosen = v.target() == null ? null : members.get(Long.valueOf(v.target()));
            return new JiraValue("USER", v.sourceId(), v.name(), v.detail(), v.uses(), v.target(),
                    chosen == null ? null : chosen.name(), v.decidedBy(),
                    v.target() != null || guess == null ? null : new JiraSuggestion(v.candidate(), guess.name(), false));
        }
        JiraValueMatcher.Suggestion s = target == null ? null : JiraValueMatcher.suggest(v, target);
        String name = v.target() == null || target == null ? null : v.target().equals(JiraValueMatcher.SKIP) ? "옮기지 않음"
                : JiraValueMatcher.options(v.kind(), target).stream().filter(o -> o.id().equals(v.target()))
                .map(JiraValueMatcher.Option::name).findFirst().orElse(null);
        return new JiraValue(v.kind(), v.sourceId(), v.name(), null, v.uses(), v.target(), name, v.decidedBy(),
                s == null ? null : new JiraSuggestion(s.target(), s.name(), s.exact()));
    }

    // -- 점검·실행 ---------------------------------------------------------

    public JiraPreflightResponse preflight(long userId, long id) {
        JiraImportStore.Job job = adminJob(userId, id);
        List<JiraCheck> checks = new ArrayList<>();
        JiraImportStore.Totals t = store.totals(id);
        if (job.syncedAt() == null) {
            checks.add(new JiraCheck("NOT_ANALYZED", "BLOCK", job.status().equals("ANALYZING")
                    ? "원본을 읽는 중입니다 — 끝나면 다시 확인하세요" : "원본 점검을 끝내지 못했습니다 — 점검을 다시 하세요"));
        } else {
            checks.add(new JiraCheck("SOURCE_OK", "OK", "이슈 %,d개, 댓글 %,d개, 첨부 %,d개(%s)를 확인했습니다".formatted(
                    t.issues(), t.comments(), t.attachments(), JiraIssueImporter.human(t.attachmentBytes()))));
        }
        if (job.token() == null) {
            checks.add(new JiraCheck("TOKEN_MISSING", "BLOCK", "원본 토큰을 다시 입력하세요"));
        }
        store.log(id, "WARN", 0, 200).stream().filter(l -> l.code().startsWith("SOURCE_") || l.code().startsWith("SCAN_"))
                .forEach(l -> checks.add(new JiraCheck(l.code(), "WARN", l.message())));
        if (job.targetProjectId() == null) {
            checks.add(new JiraCheck("TARGET_MISSING", "BLOCK", "대상 프로젝트를 고르세요"));
            return new JiraPreflightResponse(true, checks, 0, List.of());
        }
        AlmImportClient.ProjectInfo target;
        try {
            target = target(job.targetProjectId());
        } catch (ConflictException e) {
            checks.add(new JiraCheck("TARGET_GONE", "BLOCK", e.getMessage()));
            return new JiraPreflightResponse(true, checks, 0, List.of());
        }
        matchExact(id, target);
        checks.add(target.key().equals(job.projectKey())
                ? new JiraCheck("KEYS_KEPT", "OK", "이슈 키를 그대로 씁니다")
                : new JiraCheck("KEYS_CHANGE", "WARN", "대상 프로젝트 키가 달라 번호만 그대로입니다(" + job.projectKey()
                + "-12 → " + target.key() + "-12)"));
        List<JiraConflict> conflicts = new ArrayList<>();
        long conflictCount = conflicts(job, target, conflicts);
        if (conflictCount > 0) {
            checks.add(new JiraCheck("KEY_CONFLICT", "BLOCK", "대상 프로젝트에 같은 번호의 이슈가 " + conflictCount
                    + "개 있습니다 — 빈 프로젝트를 고르거나, 겹치는 이슈를 빼고 가져오세요"));
        }
        List<JiraImportStore.Value> values = store.values(id);
        List<JiraImportStore.Value> open = undecided(values, target);
        if (!open.isEmpty()) {
            checks.add(new JiraCheck("VALUES_UNMAPPED", "BLOCK", "짝짓지 않은 값이 " + open.size() + "개 있습니다: " + names(open)));
        }
        workflowCheck(id, values, target).ifPresent(checks::add);
        long strangers = values.stream().filter(v -> v.kind().equals("USER") && v.target() == null).count();
        if (strangers > 0) {
            checks.add(new JiraCheck("USERS_UNMAPPED", "WARN", "짝짓지 않은 사람이 " + strangers
                    + "명 있습니다 — 글에는 원래 이름만 남고, 담당자는 비워 둡니다"));
        }
        if (job.options().attachments()) {
            checkAttachments(id, job.runNo(), t, target, checks);
        }
        if (!job.options().securedIssues()) {
            checks.add(new JiraCheck("SECURED_ISSUES_SKIPPED", "INFO", "보안 수준이 걸린 이슈는 가져오지 않습니다"));
        }
        checks.add(new JiraCheck("RESTRICTED_SKIPPED", "INFO", "공개 범위가 제한된 댓글과 작업 기록은 가져오지 않고 목록으로 남깁니다"));
        checks.add(new JiraCheck("NOT_IMPORTED", "INFO", "스프린트·사용자 지정 필드·변경 이력·외부 링크는 옮기지 않습니다"));
        return new JiraPreflightResponse(checks.stream().anyMatch(c -> c.level().equals("BLOCK")), checks, conflictCount,
                conflicts);
    }

    /** 타입마다 쓸 수 있는 상태가 다르다 — 하나씩은 맞게 짝지어도 함께는 거부되는 짝을 실행 전에 찾는다. */
    private Optional<JiraCheck> workflowCheck(long id, List<JiraImportStore.Value> values, AlmImportClient.ProjectInfo target) {
        Map<String, JiraImportStore.Value> known = new HashMap<>();
        values.forEach(v -> known.put(v.kind() + ":" + v.sourceId(), v));
        List<String> broken = new ArrayList<>();
        for (JiraImportStore.Workflow w : store.workflows(id)) {
            JiraImportStore.Value type = known.get("TYPE:" + w.type());
            JiraImportStore.Value status = known.get("STATUS:" + w.status());
            if (type == null || status == null || type.target() == null || status.target() == null
                    || !validTarget("STATUS", status.target(), target)) {
                continue; // 안 정한 값은 위의 점검이 잡는다
            }
            List<String> allowed = target.statusIdsByType().get(type.target());
            if (allowed != null && !allowed.contains(status.target())) {
                broken.add("'" + name("TYPE", type, target) + "' 타입에는 '" + name("STATUS", status, target) + "' 상태가 없습니다(원본 '"
                        + type.name() + "' · '" + status.name() + "' 이슈 " + w.issues() + "개)");
            }
        }
        return broken.isEmpty() ? Optional.empty() : Optional.of(new JiraCheck("STATUS_NOT_ALLOWED", "BLOCK",
                String.join(", ", broken.subList(0, Math.min(5, broken.size()))) + (broken.size() > 5 ? " 외 "
                        + (broken.size() - 5) + "건" : "") + " — 타입이나 상태의 짝을 바꾸세요"));
    }

    private static String name(String kind, JiraImportStore.Value value, AlmImportClient.ProjectInfo target) {
        return JiraValueMatcher.options(kind, target).stream().filter(o -> o.id().equals(value.target()))
                .map(JiraValueMatcher.Option::name).findFirst().orElse(value.target());
    }

    private void checkAttachments(long id, int runNo, JiraImportStore.Totals t, AlmImportClient.ProjectInfo target, List<JiraCheck> checks) {
        long bytes = store.attachmentBytesWithin(id, target.maxAttachmentBytes());
        String total = JiraIssueImporter.human(bytes);
        long over = store.attachmentsOver(id, target.maxAttachmentBytes());
        if (over > 0) {
            checks.add(new JiraCheck("ATTACHMENT_OVER_LIMIT", "WARN", "이관 상한("
                    + JiraIssueImporter.human(target.maxAttachmentBytes()) + ")보다 큰 첨부가 있는 이슈가 " + over
                    + "개 있습니다 — 그 파일은 원본 링크만 남깁니다"));
        }
        if (target.storageFreeBytes() == null) {
            checks.add(new JiraCheck("STORAGE_UNKNOWN", "INFO", "WorkTrack 저장소의 남은 공간을 알 수 없습니다 — 첨부 " + total
                    + "가 들어갈 자리가 있는지 확인하세요"));
        } else if (target.storageFreeBytes() < bytes) {
            // 한 번 옮긴 뒤에는 새 파일만의 크기를 정확히 모른다(이슈 단위로 센다) — 막지 않고 알리기만 한다
            checks.add(new JiraCheck("STORAGE_LOW", runNo == 0 ? "BLOCK" : "WARN", "WorkTrack 저장소 여유("
                    + JiraIssueImporter.human(target.storageFreeBytes()) + ")가 앞으로 올릴 첨부 크기(" + total + ")보다 작습니다"));
        }
        long room = Math.min(staging.maxBytes() - staging.controlHeadroom(), staging.usage().freeBytes());
        if (!staging.writable()) {
            checks.add(new JiraCheck("STAGING_NOT_WRITABLE", "BLOCK", "이관 임시 저장 공간에 쓸 수 없습니다 — 볼륨 권한을 확인하세요"));
        } else if (Math.min(t.attachmentMax(), target.maxAttachmentBytes()) > room) {
            checks.add(new JiraCheck("STAGING_LOW", "BLOCK", "이관 임시 저장 공간(" + JiraIssueImporter.human(room)
                    + ")이 가장 큰 첨부보다 작습니다"));
        }
    }

    private long conflicts(JiraImportStore.Job job, AlmImportClient.ProjectInfo target, List<JiraConflict> sample) {
        long count = 0;
        long after = 0;
        // 대상의 마지막 번호보다 큰 번호는 겹칠 수 없다 — 빈 프로젝트면 한 번도 묻지 않는다
        while (after < target.lastIssueNumber()) {
            List<JiraImportStore.IssueRow> rows = store.issuesAfter(job.id(), after, 1000);
            if (rows.isEmpty()) {
                break;
            }
            Map<Long, JiraImportStore.IssueRow> byNumber = new HashMap<>();
            rows.forEach(r -> byNumber.put(r.number(), r));
            AlmImportClient.KeyCheck check = almCall(() -> alm.checkKeys(target.id(), List.copyOf(byNumber.keySet()), List.of()));
            for (AlmImportClient.Taken taken : check.taken()) {
                JiraImportStore.IssueRow row = byNumber.get(taken.number());
                // 지난번에 우리가 옮긴 그 이슈면 충돌이 아니다
                if (row != null && !job.importKey("issue", row.sourceId()).equals(taken.importKey())) {
                    count++;
                    if (sample.size() < CONFLICT_SAMPLE) {
                        sample.add(new JiraConflict(taken.number(), row.sourceKey(), taken.key()));
                    }
                }
            }
            after = rows.get(rows.size() - 1).number();
        }
        return count;
    }

    public JiraJobResponse run(long userId, long id, JiraRunRequest request) {
        JiraImportStore.Job job = adminJob(userId, id);
        String asked = blank(request.mode());
        String mode = asked == null ? job.runNo() == 0 ? "FULL" : "DELTA" : asked.toUpperCase(Locale.ROOT);
        if (!Set.of("FULL", "DELTA", "RETRY").contains(mode)) {
            throw new IllegalArgumentException("실행 방식은 FULL, DELTA, RETRY 가운데 하나여야 합니다");
        }
        if (job.active() || job.status().equals("PAUSED")) {
            throw new ConflictException("이미 진행 중이거나 멈춰 둔 작업입니다");
        }
        requireToken(job);
        boolean skipConflicts = Boolean.TRUE.equals(request.skipConflicts());
        preflight(userId, id).checks().stream().filter(c -> c.level().equals("BLOCK"))
                .filter(c -> !skipConflicts || !c.code().equals("KEY_CONFLICT")).findFirst().ifPresent(c -> {
                    throw new ConflictException(c.message());
                });
        // 첫 실행은 점검 때 읽은 목록으로 바로 시작한다. 점검 뒤에 생긴 이슈는 변경분 가져오기가 잡는다
        boolean rescan = !mode.equals("RETRY") && job.runNo() > 0;
        return started(() -> store.startRun(job, mode, rescan ? "SCAN" : "ISSUES", userId, skipConflicts), id);
    }

    public JiraJobResponse pause(long userId, long id) {
        adminJob(userId, id);
        if (!store.stop(id, "PAUSED", List.of("RUNNING"), null, false)) {
            throw new ConflictException("실행 중인 작업만 멈출 수 있습니다");
        }
        return response(job(id));
    }

    public JiraJobResponse resume(long userId, long id) {
        requireToken(adminJob(userId, id));
        return started(() -> store.resume(id), id);
    }

    public JiraJobResponse cancel(long userId, long id) {
        adminJob(userId, id);
        if (!store.stop(id, "CANCELLED", List.of("ANALYZING", "READY", "RUNNING", "PAUSED", "FAILED"), null, true)) {
            throw new ConflictException("이미 끝난 작업입니다");
        }
        return response(job(id));
    }

    private JiraJobResponse started(BooleanSupplier start, long id) {
        boolean started;
        try {
            started = start.getAsBoolean();
        } catch (DuplicateKeyException e) {
            throw new ConflictException("같은 대상 프로젝트로 가져오는 다른 작업이 실행 중입니다");
        }
        if (!started) {
            throw new ConflictException("지금은 시작할 수 없는 상태입니다 — 화면을 새로 고치세요");
        }
        return response(job(id));
    }

    // -- 결과 -----------------------------------------------------------

    public JiraIssuePage issues(long userId, long id, String status, int page, int size) {
        JiraImportStore.Job job = adminJob(userId, id);
        int limit = Math.max(1, Math.min(200, size));
        int at = Math.max(0, page);
        String filter = blank(status);
        return new JiraIssuePage(store.issues(id, filter, at, limit).stream().map(i -> new JiraIssueItem(
                i.sourceKey(), i.title(), i.status(), i.errorCode(), JiraCodes.text(i.errorCode()), i.targetIssueId(),
                i.targetKey(), job.issueUrl(i.sourceKey()), i.counts().comments(), i.counts().commentsDone(),
                i.counts().attachments(), i.counts().attachmentsDone(), i.counts().attachmentsFailed())).toList(),
                at, limit, store.countIssues(id, filter));
    }

    public JiraLogPage log(long userId, long id, String severity, long afterId, int size) {
        adminJob(userId, id);
        int limit = Math.max(1, Math.min(500, size));
        List<JiraImportStore.LogRow> rows = store.log(id, blank(severity), afterId, limit);
        return new JiraLogPage(rows.stream().map(r -> new JiraLogItem(r.id(), r.severity(), r.code(), r.issueKey(), r.ref(),
                r.message(), r.sourceUrl(), r.createdAt())).toList(), rows.size() < limit ? null : rows.get(limit - 1).id());
    }

    public JiraReportResponse report(long userId, long id) {
        JiraImportStore.Job job = adminJob(userId, id);
        JiraImportStore.Totals t = store.totals(id);
        AlmImportClient.Stats stats = stats(id);
        List<JiraReportLine> lines = List.of(
                line("issues", t.issues(), t.done() + t.partial(), t.skipped(), stats == null ? null : stats.issues(),
                        stats == null ? null : stats.missing().issues()),
                line("comments", t.comments(), t.commentsDone(), t.commentsSkipped(), stats == null ? null : stats.comments(),
                        stats == null ? null : stats.missing().comments()),
                line("attachments", t.attachments(), t.attachmentsDone(), 0, stats == null ? null : stats.attachments(),
                        stats == null ? null : stats.missing().attachments()),
                line("worklogs", t.worklogs(), t.worklogsDone(), t.worklogsSkipped(), stats == null ? null : stats.worklogs(),
                        null));
        boolean complete = stats != null && lines.stream().allMatch(l -> l.imported() == l.source()
                && l.target() + (l.removedLater() == null ? 0 : l.removedLater()) >= l.imported());
        return new JiraReportResponse(response(job), lines, complete);
    }

    private static JiraReportLine line(String what, long source, long imported, long skipped, Long target, Long removed) {
        return new JiraReportLine(what, source, imported, skipped, Math.max(0, source - imported - skipped), target, removed);
    }

    /** 이슈 목록과 기록을 한 파일로. 엑셀이 한글을 읽도록 BOM을 붙이고, 수식으로 읽힐 칸은 작은따옴표로 막는다. */
    public void writeCsv(long userId, long id, Appendable out) throws IOException {
        JiraImportStore.Job job = adminJob(userId, id);
        out.append('﻿');
        row(out, "구분", "원본 키", "상태", "대상 키", "제목", "댓글(원본)", "댓글(옮김)", "첨부(원본)", "첨부(옮김)", "코드", "내용",
                "원본 주소");
        long after = 0;
        List<JiraImportStore.IssueRow> issues;
        do {
            issues = store.issuesAfter(id, after, 1000);
            for (JiraImportStore.IssueRow i : issues) {
                JiraImportStore.Counts c = i.counts();
                row(out, "이슈", i.sourceKey(), i.status(), i.targetKey(), i.title(), c.comments(), c.commentsDone(),
                        c.attachments(), c.attachmentsDone(), i.errorCode(), JiraCodes.text(i.errorCode()),
                        job.issueUrl(i.sourceKey()));
                after = i.number();
            }
        } while (issues.size() == 1000);
        long last = 0;
        List<JiraImportStore.LogRow> logs;
        do {
            logs = store.log(id, null, last, 1000);
            for (JiraImportStore.LogRow l : logs) {
                row(out, l.severity(), l.issueKey(), "", "", "", "", "", "", "", l.code(), l.message(), l.sourceUrl());
                last = l.id();
            }
        } while (logs.size() == 1000);
    }

    private static void row(Appendable out, Object... cells) throws IOException {
        out.append(Arrays.stream(cells).map(JiraImportService::cell).collect(Collectors.joining(","))).append("\r\n");
    }

    private static String cell(Object value) {
        String text = value == null ? "" : value.toString();
        if (!text.isEmpty() && "=+-@\t\r".indexOf(text.charAt(0)) >= 0) {
            text = "'" + text;
        }
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }

    // -- 공통 -----------------------------------------------------------

    private JiraJobResponse response(JiraImportStore.Job j) {
        JiraImportStore.Totals t = store.totals(j.id());
        JiraImportStore.Options o = j.options();
        return new JiraJobResponse(j.id(), j.name(), j.status(), j.phase(), j.kind(), j.baseUrl(),
                new JiraProject(j.sourceProjectId(), j.projectKey(), j.sourceProjectName()), j.token() != null,
                j.targetProjectId() == null ? null
                        : new JiraTarget(j.targetProjectId(), j.targetProjectKey(), j.targetProjectName()),
                j.projectKey().equals(j.targetProjectKey()),
                new JiraOptions(o.comments(), o.attachments(), o.worklogs(), o.watchers(), o.securedIssues()), j.runNo(),
                j.runMode(), new JiraProgress(j.sourceTotal(), t.issues(), t.pending(), t.done(), t.partial(), t.failed(),
                t.skipped(), t.comments(), t.commentsDone(), t.commentsSkipped(), t.attachments(), t.attachmentBytes(),
                t.attachmentsDone(), t.attachmentsFailed(), t.worklogs(), t.worklogsDone(), t.worklogsSkipped()),
                store.logCounts(j.id()), j.errorCode(), JiraCodes.text(j.errorCode()),
                j.active() && j.errorCode() != null ? j.readyAt() : null, j.createdAt(), j.runStartedAt(), j.syncedAt(),
                j.finishedAt());
    }

    private AlmImportClient.Stats stats(long id) {
        String stored = store.targetStats(id);
        try {
            return stored == null ? null : json.readValue(stored, AlmImportClient.Stats.class);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private void requireAdmin(long userId) {
        if (!permissions.isGlobalAdmin(userId)) {
            throw new ForbiddenException("Jira 이관은 전역 관리자만 할 수 있습니다");
        }
    }

    private JiraImportStore.Job adminJob(long userId, long id) {
        requireAdmin(userId);
        return job(id);
    }

    private JiraImportStore.Job job(long id) {
        return store.job(id).orElseThrow(() -> new NotFoundException("Jira 이관 작업을 찾을 수 없습니다: " + id));
    }

    private static void requireIdle(JiraImportStore.Job job) {
        if (job.active()) {
            throw new ConflictException("진행 중에는 바꿀 수 없습니다 — 끝나거나 멈춘 뒤에 바꾸세요");
        }
    }

    /** WorkTrack이나 원본에 묻는 사이 다른 사람이 실행을 시작했거나 대상을 바꿨다. */
    private static void requireChanged(boolean changed) {
        if (!changed) {
            throw new ConflictException("그 사이 작업 상태가 바뀌었습니다 — 화면을 새로 고치세요");
        }
    }

    private static void requireToken(JiraImportStore.Job job) {
        if (job.token() == null) {
            throw new ConflictException("원본 토큰을 다시 입력하세요 — 작업이 끝나면 토큰을 지웁니다");
        }
    }

    private void requireCipher() {
        if (!cipher.isConfigured()) {
            throw new ServiceUnavailableException(SECRET_MISSING);
        }
    }

    private AlmImportClient.ProjectInfo target(long projectId) {
        return almCall(() -> alm.project(projectId));
    }

    private static <T> T almCall(Supplier<T> call) {
        try {
            return call.get();
        } catch (MigrationStageException e) {
            if (e.getCode().equals(JiraCodes.ALM_TARGET_GONE)) {
                throw new ConflictException(JiraCodes.text(e.getCode()));
            }
            throw new ServiceUnavailableException(JiraCodes.text(e.getCode()));
        }
    }

    /** 원본이 거부한 것은 사용자가 고칠 값(400), 원본이 내려간 것은 503. */
    private static <T> T remote(Supplier<T> call) {
        try {
            return call.get();
        } catch (MigrationStageException e) {
            if (e.isRetryable()) {
                throw new ServiceUnavailableException(JiraCodes.text(e.getCode()));
            }
            throw new IllegalArgumentException(JiraCodes.text(e.getCode()));
        }
    }

    private JiraCredentials credentials(JiraSource source) {
        return new JiraCredentials(source.kind(), source.baseUrl(), source.email(), source.token())
                .requireTransport(properties.allowHttp());
    }

    /** JQL에 그대로 들어가는 값이다 — Jira가 허용하는 모양만 받는다. */
    private static String projectKey(String raw) {
        String key = raw.trim().toUpperCase(Locale.ROOT);
        if (!key.matches("[A-Z][A-Z0-9_]{0,63}")) {
            throw new IllegalArgumentException("프로젝트 키가 올바르지 않습니다 — 영문으로 시작하고 영문·숫자·밑줄만 씁니다");
        }
        return key;
    }

    private static JiraProject project(JsonNode node) {
        String id = JiraClient.text(node, "id");
        String key = JiraClient.text(node, "key");
        if (id == null || key == null || !key.matches("[A-Z][A-Z0-9_]{0,63}")) {
            throw MigrationStageException.permanent(JiraCodes.INVALID_RESPONSE);
        }
        return new JiraProject(id, key, Objects.requireNonNullElse(JiraClient.text(node, "name"), key));
    }

    private static String names(List<JiraImportStore.Value> values) {
        String shown = values.stream().limit(5).map(v -> JiraValueMatcher.kindName(v.kind()) + " '" + v.name() + "'")
                .collect(Collectors.joining(", "));
        return values.size() > 5 ? shown + " 외 " + (values.size() - 5) + "개" : shown;
    }

    private static String blank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
