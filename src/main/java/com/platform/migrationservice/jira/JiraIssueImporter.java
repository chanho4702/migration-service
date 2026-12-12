package com.platform.migrationservice.jira;

import com.fasterxml.jackson.databind.JsonNode;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/**
 * 이슈 하나를 원본에서 새로 읽어 WorkTrack에 쓴다. 순서는 이슈(설명 없이) → 첨부 → 설명 → 댓글 → 작업 기록 → 감시자다 —
 * 본문의 그림 주소를 바꾸려면 첨부 id가 먼저 있어야 한다.
 *
 * 중간에 끊기면 처음부터 다시 한다. 쓰기는 모두 원본 id로 멱등이고, 이미 올린 첨부는 내려받기 전에 물어 건너뛴다.
 */
@Component
@RequiredArgsConstructor
class JiraIssueImporter {

    /** 자동화 에이전트(agent-service)가 이 라벨이 붙은 할 일을 스스로 집어 간다 — 이관한 이슈가 대상이 되면 안 된다. */
    static final String AGENT_LABEL = "auto";
    private static final int MAX_BODY = 1_000_000;
    /** WorkTrack 화면에서 편집할 수 있는 설명 길이. 더 길면 보이지만 편집 저장이 막힌다. */
    private static final int EDITABLE_BODY = 50_000;
    private static final int COMMENT_BATCH_CHARS = 2_000_000;
    private static final DateTimeFormatter JIRA_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss[.SSS][XXX][XX]");

    private final JiraClient jira;
    private final AlmImportClient alm;
    private final JiraImportStore store;
    private final JiraPeople people;
    private final JiraAttachmentCopier attachments;

    record Result(String status, String errorCode, Long targetId, String targetKey, JiraImportStore.Counts counts) {
    }

    /** 사람이 멈췄거나 점유를 잃었다 — 결과를 쓰지 않고 그만둔다. */
    static final class AbandonedException extends RuntimeException {
        AbandonedException() {
            super(null, null, false, false);
        }
    }

    Result run(JiraImportStore.Job job, JiraCredentials credentials, AlmImportClient.ProjectInfo target,
               JiraImportStore.IssueRow row, BooleanSupplier held) {
        return new Run(job, credentials, target, row, held).run();
    }

    private final class Run {
        private final JiraImportStore.Job job;
        private final JiraCredentials credentials;
        private final AlmImportClient.ProjectInfo target;
        private final JiraImportStore.IssueRow row;
        private final BooleanSupplier held;
        private final AlmImportClient.Scope scope;
        private final JiraPeople.Session session;
        private final Map<String, Long> imageById = new HashMap<>();
        private final Map<String, Long> imageByName = new HashMap<>();
        private final Map<String, Optional<String>> importedIssues = new HashMap<>();
        private String key;
        private int commentsTotal;
        private int commentsDone;
        private int commentsSkipped;
        private int attachmentsTotal;
        private long attachmentBytes;
        private long attachmentMax;
        private int attachmentsDone;
        private int attachmentsFailed;
        private int worklogsTotal;
        private int worklogsDone;
        private int worklogsSkipped;

        Run(JiraImportStore.Job job, JiraCredentials credentials, AlmImportClient.ProjectInfo target,
            JiraImportStore.IssueRow row, BooleanSupplier held) {
            this.job = job;
            this.credentials = credentials;
            this.target = target;
            this.row = row;
            this.held = held;
            this.key = row.sourceKey();
            this.scope = new AlmImportClient.Scope(target.id(), job.runBy(), job.source());
            this.session = people.session(job.id());
            JiraImportStore.Counts before = row.counts();
            this.commentsTotal = before.comments();
            this.attachmentsTotal = before.attachments();
            this.attachmentBytes = before.attachmentBytes();
            this.attachmentMax = before.attachmentMax();
            this.worklogsTotal = before.worklogs();
        }

        Result run() {
            store.clearIssueLog(job.id(), row.sourceKey());
            JsonNode issue = jira.issue(credentials, row.sourceId());
            JsonNode fields = issue.path("fields");
            key = JiraClient.text(issue, "key") == null ? row.sourceKey() : JiraClient.text(issue, "key");
            if (!key.equals(job.projectKey() + "-" + row.number())) {
                // 점검 뒤 다른 프로젝트로 옮겨진 이슈 — 번호가 달라 그대로 넣으면 남의 자리를 차지한다
                warn("ISSUE_MOVED", "", "원본에서 " + key + "(으)로 옮겨진 이슈라 가져오지 않았습니다");
                return result("SKIPPED", "ISSUE_MOVED", null);
            }
            if (fields.path("security").isObject() && !job.options().securedIssues()) {
                warn("ISSUE_RESTRICTED", "", "보안 수준('" + name(fields.path("security")) + "')이 걸린 이슈라 가져오지 않았습니다");
                return result("SKIPPED", "ISSUE_RESTRICTED", null);
            }
            notImported(issue);

            boolean copyFiles = job.options().attachments() && !fields.path("attachment").isEmpty();
            AlmImportClient.Issue request = request(fields);
            if (!copyFiles) {
                request = request.withDescription(description(issue));
            }
            String importKey = job.importKey("issue", row.sourceId());
            checkHeld();
            AlmImportClient.IssueResult saved;
            try {
                saved = alm.putIssue(scope, importKey, request);
            } catch (AlmImportClient.RejectedException e) {
                if (e.getCode().equals(JiraCodes.KEY_CONFLICT) && job.options().skipConflicts()) {
                    warn(JiraCodes.KEY_CONFLICT, "", e.detail());
                    return result("SKIPPED", JiraCodes.KEY_CONFLICT, null);
                }
                throw e;
            }
            if (saved.gone()) {
                warn("TARGET_" + saved.outcome(), "", "WorkTrack에서 사람이 " + (saved.outcome().equals("DELETED") ? "지운" : "보관한")
                        + " 이슈라 건드리지 않았습니다");
                return result("SKIPPED", "TARGET_" + saved.outcome(), saved);
            }
            Set<String> kept = new LinkedHashSet<>(saved.keptFields());
            if (job.options().attachments()) {
                copyAttachments(saved.issueId(), fields.path("attachment"));
            } else if (attachmentsTotal > 0) {
                info("ATTACHMENTS_OFF", "", "첨부를 가져오지 않도록 설정해 " + attachmentsTotal + "개를 남겨 두었습니다");
            }
            if (copyFiles) {
                checkHeld();
                kept.addAll(alm.putIssue(scope, importKey, request.withDescription(description(issue))).keptFields());
            }
            if (!kept.isEmpty()) {
                info("KEPT_LOCAL_CHANGE", "", "WorkTrack에서 고친 값을 그대로 두었습니다: "
                        + kept.stream().map(JiraIssueImporter::fieldName).collect(Collectors.joining(", ")));
            }
            relations(fields, issue);
            if (job.options().comments()) {
                copyComments(saved.issueId());
            }
            if (job.options().worklogs()) {
                copyWorklogs(saved.issueId());
            }
            if (job.options().watchers()) {
                copyWatchers(saved.issueId(), fields, importKey);
            }
            store.saveBodyLinks(row, importedIssues.entrySet().stream().filter(e -> e.getValue().isEmpty())
                    .map(Map.Entry::getKey).collect(Collectors.toSet()));
            boolean partial = attachmentsFailed > 0;
            return result(partial ? "PARTIAL" : "DONE", partial ? "ATTACHMENT_FAILED" : null, saved);
        }

        private Result result(String status, String code, AlmImportClient.IssueResult saved) {
            return new Result(status, code, saved == null ? null : saved.issueId(), saved == null ? null : saved.key(),
                    new JiraImportStore.Counts(commentsTotal, commentsDone, commentsSkipped, attachmentsTotal,
                            attachmentBytes, attachmentMax, attachmentsDone, attachmentsFailed, worklogsTotal,
                            worklogsDone, worklogsSkipped));
        }

        // -- 이슈 필드 ----------------------------------------------------

        private AlmImportClient.Issue request(JsonNode fields) {
            String title = JiraClient.text(fields, "summary");
            String cut = JiraScan.cut(title == null ? key : title);
            if (title != null && title.length() > 300) {
                warn("TITLE_CUT", "", "제목이 300자를 넘어 줄였습니다");
            }
            String status = mapped(JiraScan.status(fields));
            JiraImportStore.Value resolutionValue = JiraScan.resolution(fields);
            boolean complete = target.statuses().stream().anyMatch(s -> s.id().equals(status) && "complete".equals(s.kind()));
            String resolution = null;
            if (complete) {
                // 완료 상태에는 해결 값이 있어야 한다. 원본에 없으면 "완료"로 본다
                String chosen = resolutionValue == null ? "DONE" : mapped(resolutionValue);
                resolution = chosen == null ? "DONE" : chosen;
            } else if (resolutionValue != null) {
                warn("RESOLUTION_DROPPED", "", "완료 상태가 아니어서 해결 값('" + resolutionValue.name() + "')을 옮기지 않았습니다");
            }
            Instant created = time(fields, "created", Instant.now());
            JiraPeople.Person reporter = session.person(fields.path("reporter"));
            JiraPeople.Person assignee = fields.path("assignee").isObject() ? session.person(fields.path("assignee")) : null;
            if (assignee != null && assignee.id() == 0) {
                warn("ASSIGNEE_UNMAPPED", "", "담당자 '" + assignee.name() + "'을(를) 짝짓지 않아 담당자 없음으로 두었습니다");
            }
            String restrictedUrl = job.issueUrl(key);
            return new AlmImportClient.Issue(row.number(), cut, null, mapped(JiraScan.type(fields)), status,
                    mapped(JiraScan.priority(fields)), assignee == null ? null : assignee.idOrNull(), reporter.id(),
                    reporter.name(), restrictedUrl, date(fields, "duedate"), hours(fields.path("timeoriginalestimate")),
                    labels(fields.path("labels")), resolution,
                    resolution == null ? null : time(fields, "resolutiondate", null), components(fields.path("components")),
                    fixVersion(fields.path("fixVersions")), created, time(fields, "updated", created));
        }

        /** 짝지은 우리 값. 이름이 똑같은 값은 처음 봐도 쓰고, 나머지는 관리자가 짝지을 때까지 실패로 둔다. */
        private String mapped(JiraImportStore.Value value) {
            if (value == null) {
                throw MigrationStageException.permanent(JiraCodes.INVALID_RESPONSE);
            }
            JiraImportStore.Value stored = store.value(job.id(), value.kind(), value.sourceId()).orElse(null);
            if (stored == null) {
                store.addValue(job.id(), value, false);
            }
            String chosen = stored == null ? null : stored.target();
            if (chosen == null) {
                JiraValueMatcher.Suggestion same = JiraValueMatcher.suggest(value, target);
                if (same == null || !same.exact()) {
                    throw new AlmImportClient.RejectedException(JiraCodes.VALUE_UNMAPPED,
                            JiraValueMatcher.kindName(value.kind()) + " '" + value.name() + "'을(를) 짝지어 주세요");
                }
                store.decide(job.id(), value.kind(), value.sourceId(), same.target(), "AUTO");
                chosen = same.target();
            }
            return chosen.equals(JiraValueMatcher.SKIP) ? null : chosen;
        }

        private List<String> labels(JsonNode node) {
            Set<String> labels = new LinkedHashSet<>();
            for (JsonNode label : node) {
                String value = label.asText("").trim();
                if (value.isEmpty()) {
                    continue;
                }
                if (value.toLowerCase(Locale.ROOT).equals(AGENT_LABEL)) {
                    labels.add(value + "-jira");
                    warn("LABEL_RENAMED", value, "라벨 '" + value + "'은(는) AI 직원이 일을 스스로 집어 가는 표시라 '" + value
                            + "-jira'로 바꿨습니다");
                } else if (value.length() > 80) {
                    labels.add(value.substring(0, 80));
                    warn("LABEL_CUT", value.substring(0, 80), "라벨이 80자를 넘어 줄였습니다");
                } else {
                    labels.add(value);
                }
            }
            if (labels.size() > 50) {
                warn("LABELS_CUT", "", "라벨이 50개를 넘어 " + (labels.size() - 50) + "개를 옮기지 않았습니다");
            }
            return labels.stream().limit(50).toList();
        }

        private List<String> components(JsonNode node) {
            Set<String> names = new LinkedHashSet<>();
            for (JsonNode component : node) {
                String name = name(component);
                if (name.length() > 80) {
                    warn("COMPONENT_CUT", name.substring(0, 80), "컴포넌트 이름이 80자를 넘어 줄였습니다");
                    name = name.substring(0, 80);
                }
                if (!name.isBlank()) {
                    names.add(name);
                }
            }
            return names.stream().limit(100).toList();
        }

        private AlmImportClient.FixVersion fixVersion(JsonNode versions) {
            if (versions.isEmpty()) {
                return null;
            }
            if (versions.size() > 1) {
                List<String> rest = new ArrayList<>();
                versions.forEach(v -> rest.add(name(v)));
                warn("FIX_VERSIONS_CUT", "", "수정 버전은 하나만 옮깁니다. 첫 버전만 남겼습니다: " + String.join(", ", rest));
            }
            JsonNode first = versions.get(0);
            return new AlmImportClient.FixVersion(name(first), first.path("released").asBoolean(false),
                    first.path("archived").asBoolean(false), date(first, "releaseDate"));
        }

        // -- 본문 ---------------------------------------------------------

        private String description(JsonNode issue) {
            return body(JiraClient.text(issue.path("renderedFields"), "description"),
                    issue.path("fields").path("description"), "", "설명");
        }

        /** rendered가 원본이 그려 준 HTML이다. 없으면 글자만 건진다. */
        private String body(String rendered, JsonNode raw, String ref, String what) {
            String html;
            if (rendered != null) {
                JiraHtml.Result converted = JiraHtml.convert(rendered, new JiraHtml.Context(job.baseUrl(), job.projectKey(),
                        this::importedIssue, this::inlineImage, session::mentioned));
                html = converted.html();
                if (converted.missingImages() > 0) {
                    warn("IMAGE_MISSING", ref, what + "의 그림 " + converted.missingImages() + "개를 찾지 못해 이름만 남겼습니다");
                }
            } else if (raw.isNull() || raw.isMissingNode()) {
                return "";
            } else {
                html = JiraHtml.plain(raw);
                warn("BODY_PLAIN", ref, what + "의 서식을 읽지 못해 글자만 옮겼습니다");
            }
            if (html.length() > MAX_BODY) {
                warn("BODY_TOO_LONG", ref, what + "이(가) 너무 길어 원본 링크만 남겼습니다");
                return "<p>본문이 너무 길어 옮기지 못했습니다. <a href=\"" + job.issueUrl(key) + "\">원본 보기</a></p>";
            }
            if (ref.isEmpty() && html.length() > EDITABLE_BODY) {
                warn("BODY_LONG", ref, "설명이 5만 자를 넘습니다. 볼 수는 있지만 화면에서 고쳐 저장하려면 줄여야 합니다");
            }
            return html;
        }

        /** 실제로 옮긴 이슈만 우리 주소로 바꾼다. 나머지는 원본 주소를 두고 적어 둔다 — 나중에 옮기면 이 이슈를 다시 처리한다. */
        private String importedIssue(long number) {
            if (number == row.number()) {
                return target.key() + "-" + number;
            }
            String sourceKey = job.projectKey() + "-" + number;
            return importedIssues.computeIfAbsent(sourceKey, k -> store.importedKey(job.id(), k)).orElse(null);
        }

        private Long inlineImage(JiraHtml.ImageRef ref) {
            Long found = ref.id() == null ? null : imageById.get(ref.id());
            return found != null ? found : imageByName.get(ref.filename());
        }

        // -- 첨부 ---------------------------------------------------------

        private void copyAttachments(long issueId, JsonNode files) {
            attachmentsTotal = files.size();
            attachmentBytes = 0;
            attachmentMax = 0;
            List<String> keys = new ArrayList<>();
            for (JsonNode file : files) {
                long size = file.path("size").asLong(0);
                attachmentBytes += size;
                attachmentMax = Math.max(attachmentMax, size);
                keys.add(job.importKey("attachment", required(file, "id")));
            }
            Map<String, AlmImportClient.Attachment> known = new HashMap<>();
            for (int from = 0; from < keys.size(); from += 1000) {
                known.putAll(alm.findAttachments(target.id(), keys.subList(from, Math.min(from + 1000, keys.size()))));
            }
            for (JsonNode file : files) {
                checkHeld();
                String id = required(file, "id");
                String importKey = job.importKey("attachment", id);
                String filename = JiraClient.text(file, "filename") == null ? "attachment-" + id : JiraClient.text(file, "filename");
                AlmImportClient.Attachment saved = known.get(importKey);
                if (saved == null) {
                    saved = copy(issueId, file, id, importKey, filename);
                }
                if (saved == null) {
                    attachmentsFailed++;
                    continue;
                }
                attachmentsDone++;
                if (saved.inlineImage() && !"DELETED".equals(saved.outcome())) {
                    imageById.put(id, saved.attachmentId());
                    // 같은 이름이 여럿이면 나중 것 — Jira도 이름으로 가리키면 최근 파일을 보여 준다
                    imageByName.put(filename, saved.attachmentId());
                }
            }
        }

        /** 다시 해도 안 될 실패는 기록하고 null — 파일 하나 때문에 이슈와 댓글까지 못 옮기지 않는다. */
        private AlmImportClient.Attachment copy(long issueId, JsonNode file, String id, String importKey, String filename) {
            long size = file.path("size").asLong(0);
            String reason;
            if (size <= 0) {
                reason = "빈 파일이라 저장할 수 없습니다";
            } else if (size > target.maxAttachmentBytes()) {
                reason = "크기(" + human(size) + ")가 이관 상한(" + human(target.maxAttachmentBytes()) + ")을 넘습니다";
            } else {
                JiraPeople.Person author = session.person(file.path("author"));
                try {
                    return attachments.copy(credentials, scope, issueId, new JiraAttachmentCopier.Source(id, filename, size,
                            importKey, author.id(), author.name(), time(file, "created", Instant.now())), job.id());
                } catch (MigrationStageException e) {
                    boolean lastTry = row.attempts() + 1 >= attachments.maxAttempts();
                    boolean wholeJob = Set.of(JiraCodes.AUTH, JiraCodes.ALM_AUTH).contains(e.getCode());
                    if (wholeJob || e.isDeferral() || JiraCodes.ALM_UNAVAILABLE.equals(e.getCode()) || e.isRetryable() && !lastTry) {
                        throw e;
                    }
                    reason = e instanceof AlmImportClient.RejectedException r && !r.detail().isBlank() ? r.detail()
                            : JiraCodes.text(e.getCode());
                }
            }
            store.log(job.id(), "ERROR", "ATTACHMENT_FAILED", row.sourceKey(), id,
                    "첨부 '" + filename + "'을(를) 옮기지 못했습니다 — " + reason,
                    job.baseUrl() + "/secure/attachment/" + JiraClient.encode(id) + "/" + JiraClient.encode(filename));
            return null;
        }

        // -- 댓글·작업 기록·감시자 -------------------------------------------

        private void copyComments(long issueId) {
            int seen = 0;
            JiraClient.Paged page;
            do {
                checkHeld();
                page = jira.comments(credentials, row.sourceId(), seen);
                List<AlmImportClient.Comment> batch = new ArrayList<>();
                int chars = 0;
                for (JsonNode comment : page.items()) {
                    String id = required(comment, "id");
                    String limited = restriction(comment);
                    if (limited != null) {
                        commentsSkipped++;
                        store.log(job.id(), "WARN", "COMMENT_RESTRICTED", row.sourceKey(), id,
                                "공개 범위가 제한된 댓글(" + limited + ")이라 옮기지 않았습니다",
                                job.issueUrl(key) + "?focusedCommentId=" + JiraClient.encode(id));
                        continue;
                    }
                    JiraPeople.Person author = session.person(comment.path("author"));
                    String html = body(JiraClient.text(comment, "renderedBody"), comment.path("body"), id, "댓글");
                    Instant created = time(comment, "created", Instant.now());
                    Instant updated = time(comment, "updated", null);
                    batch.add(new AlmImportClient.Comment(job.importKey("comment", id), author.id(), author.name(), html,
                            created, created.equals(updated) ? null : updated));
                    chars += html.length();
                    if (chars > COMMENT_BATCH_CHARS) {
                        commentsDone += alm.putComments(scope, issueId, List.copyOf(batch)).items().size();
                        batch.clear();
                        chars = 0;
                    }
                }
                if (!batch.isEmpty()) {
                    commentsDone += alm.putComments(scope, issueId, batch).items().size();
                }
                seen += page.items().size();
            } while (!page.last());
            commentsTotal = Math.max(page.total(), seen);
            if (seen < page.total()) {
                warn("COMMENTS_PARTIAL", "", "원본은 댓글이 " + page.total() + "개라고 했지만 " + seen + "개만 받았습니다");
            }
        }

        private void copyWorklogs(long issueId) {
            int seen = 0;
            JiraClient.Paged page;
            do {
                checkHeld();
                try {
                    page = jira.worklogs(credentials, row.sourceId(), seen);
                } catch (MigrationStageException e) {
                    // 시간 추적을 끈 사이트는 404다
                    if (e.getCode().equals(JiraCodes.NOT_FOUND) || e.getCode().equals(JiraCodes.FORBIDDEN)) {
                        if (worklogsTotal > 0) {
                            warn("WORKLOGS_UNREADABLE", "", "작업 기록을 읽을 권한이 없어 옮기지 못했습니다");
                        }
                        return;
                    }
                    throw e;
                }
                List<AlmImportClient.Worklog> batch = new ArrayList<>();
                for (JsonNode worklog : page.items()) {
                    String id = required(worklog, "id");
                    String limited = restriction(worklog);
                    BigDecimal hours = hours(worklog.path("timeSpentSeconds"));
                    if (limited != null || hours == null) {
                        worklogsSkipped++;
                        warn(limited == null ? "WORKLOG_EMPTY" : "WORKLOG_RESTRICTED", id, limited == null
                                ? "시간이 0인 작업 기록이라 옮기지 않았습니다"
                                : "공개 범위가 제한된 작업 기록(" + limited + ")이라 옮기지 않았습니다");
                        continue;
                    }
                    JiraPeople.Person author = session.person(worklog.path("author"));
                    Instant created = time(worklog, "created", Instant.now());
                    String comment = JiraHtml.plainText(worklog.path("comment"));
                    batch.add(new AlmImportClient.Worklog(job.importKey("worklog", id), author.id(), author.name(), hours,
                            comment.isEmpty() ? null : comment, day(worklog, "started", created), created));
                }
                for (int from = 0; from < batch.size(); from += 100) {
                    worklogsDone += alm.putWorklogs(scope, issueId, batch.subList(from, Math.min(from + 100, batch.size())))
                            .items().size();
                }
                seen += page.items().size();
            } while (!page.last());
            worklogsTotal = Math.max(page.total(), seen);
        }

        private void copyWatchers(long issueId, JsonNode fields, String importKey) {
            int count = fields.path("watches").path("watchCount").asInt(0);
            if (count == 0) {
                return;
            }
            List<JsonNode> watchers;
            try {
                watchers = jira.watchers(credentials, row.sourceId());
            } catch (MigrationStageException e) {
                if (e.getCode().equals(JiraCodes.FORBIDDEN) || e.getCode().equals(JiraCodes.NOT_FOUND)) {
                    warn("WATCHERS_UNREADABLE", "", "감시자 " + count + "명을 볼 권한이 없어 옮기지 못했습니다");
                    return;
                }
                throw e;
            }
            List<String> unknown = new ArrayList<>();
            Set<Long> ids = new LinkedHashSet<>();
            for (JsonNode watcher : watchers) {
                JiraPeople.Person person = session.person(watcher);
                if (person.id() == 0) {
                    unknown.add(person.name());
                } else {
                    ids.add(person.id());
                }
            }
            if (!unknown.isEmpty()) {
                warn("WATCHERS_UNMAPPED", "", "짝짓지 않은 감시자 " + unknown.size() + "명을 옮기지 않았습니다: "
                        + String.join(", ", unknown.subList(0, Math.min(20, unknown.size()))));
            }
            if (!ids.isEmpty()) {
                List<Long> all = List.copyOf(ids);
                for (int from = 0; from < all.size(); from += 1000) {
                    alm.putWatchers(scope, issueId, importKey, all.subList(from, Math.min(from + 1000, all.size())));
                }
            }
        }

        // -- 관계 ---------------------------------------------------------

        private void relations(JsonNode fields, JsonNode issue) {
            String parent = JiraClient.text(fields.path("parent"), "key");
            if (parent == null) {
                parent = epicKey(fields, issue.path("schema"));
            }
            if (parent != null) {
                store.addRelation(job.id(), new JiraImportStore.Relation("PARENT", row.sourceId(), row.sourceKey(), parent,
                        null, null));
            }
            for (JsonNode link : fields.path("issuelinks")) {
                String id = required(link, "id");
                JiraImportStore.Value type = JiraScan.linkType(link);
                if (type == null) {
                    continue;
                }
                store.addValue(job.id(), type, false);
                String outward = JiraClient.text(link.path("outwardIssue"), "key");
                String inward = JiraClient.text(link.path("inwardIssue"), "key");
                // outwardIssue가 있으면 "이 이슈가 저 이슈를 (막음)"이다
                if (outward != null || inward != null) {
                    store.addRelation(job.id(), new JiraImportStore.Relation("LINK", id,
                            outward != null ? row.sourceKey() : inward, outward != null ? outward : row.sourceKey(),
                            type.sourceId(), null));
                }
            }
        }

        /** 설치형 Jira의 에픽은 상위 이슈가 아니라 별도 필드(Epic Link)에 키로 들어 있다. */
        private String epicKey(JsonNode fields, JsonNode schema) {
            for (Map.Entry<String, JsonNode> field : fields.properties()) {
                if (schema.path(field.getKey()).path("custom").asText("").endsWith(":gh-epic-link")
                        && field.getValue().isTextual()) {
                    return field.getValue().asText();
                }
            }
            return null;
        }

        // -- 안 옮기는 것을 드러내기 --------------------------------------------

        /** 값이 들어 있는데 옮기지 않는 필드를 작업 단위로 한 번씩 적는다. */
        private void notImported(JsonNode issue) {
            JsonNode fields = issue.path("fields");
            Map<String, String> plain = new LinkedHashMap<>();
            plain.put("environment", "환경");
            plain.put("versions", "영향 받는 버전");
            plain.forEach((field, label) -> {
                if (!empty(fields.path(field))) {
                    store.log(job.id(), "INFO", "FIELD_NOT_IMPORTED", "", field, "'" + label + "' 필드는 옮기지 않습니다", null);
                }
            });
            for (Map.Entry<String, JsonNode> field : fields.properties()) {
                String id = field.getKey();
                if (!id.startsWith("customfield_") || empty(field.getValue())) {
                    continue;
                }
                String type = issue.path("schema").path(id).path("custom").asText("");
                if (type.endsWith(":gh-lexo-rank") || type.endsWith(":gh-epic-link") || type.contains("devsummary")) {
                    continue; // 정렬 값·에픽(상위 이슈로 옮긴다)·개발 패널 요약은 사람이 적은 값이 아니다
                }
                String label = issue.path("names").path(id).asText(id);
                boolean sprint = type.endsWith(":gh-sprint");
                store.log(job.id(), "INFO", sprint ? "SPRINT_NOT_IMPORTED" : "CUSTOM_FIELD_NOT_IMPORTED", "", id,
                        sprint ? "스프린트는 옮기지 않습니다" : "사용자 지정 필드 '" + label + "'은(는) 옮기지 않습니다", null);
            }
        }

        private static boolean empty(JsonNode value) {
            return value.isMissingNode() || value.isNull() || value.isContainerNode() && value.isEmpty()
                    || value.isTextual() && (value.asText().isBlank() || value.asText().equals("{}"));
        }

        private void checkHeld() {
            if (!held.getAsBoolean()) {
                throw new AbandonedException();
            }
        }

        private void warn(String code, String ref, String message) {
            store.log(job.id(), "WARN", code, row.sourceKey(), ref, message, job.issueUrl(key));
        }

        private void info(String code, String ref, String message) {
            store.log(job.id(), "INFO", code, row.sourceKey(), ref, message, job.issueUrl(key));
        }
    }

    /** 보는 사람이 정해진 글이면 그 범위 이름, 누구나 보는 글이면 null. */
    private static String restriction(JsonNode node) {
        JsonNode visibility = node.path("visibility");
        if (visibility.isObject() && !visibility.isEmpty()) {
            String value = JiraClient.text(visibility, "value");
            return value == null ? "대상 미상" : value;
        }
        // 서비스 관리의 내부 메모 — 고객에게 보이지 않는 글이다
        if (node.path("jsdPublic").isBoolean() && !node.path("jsdPublic").asBoolean()) {
            return "내부 메모";
        }
        for (JsonNode property : node.path("properties")) {
            if ("sd.public.comment".equals(property.path("key").asText())
                    && property.path("value").path("internal").asText("").equals("true")) {
                return "내부 메모";
            }
        }
        return null;
    }

    private static String required(JsonNode node, String field) {
        String value = JiraClient.text(node, field);
        if (value == null) {
            throw MigrationStageException.permanent(JiraCodes.INVALID_RESPONSE);
        }
        return value;
    }

    private static String name(JsonNode node) {
        String name = JiraClient.text(node, "name");
        return name == null ? "" : name.trim();
    }

    /** 초 → 시간(소수 둘째 자리). 0이면 null. */
    static BigDecimal hours(JsonNode seconds) {
        if (!seconds.isNumber() || seconds.asLong() <= 0) {
            return null;
        }
        return BigDecimal.valueOf(seconds.asLong()).divide(BigDecimal.valueOf(3600), 2, RoundingMode.HALF_UP)
                .max(new BigDecimal("0.01"));
    }

    static Instant time(JsonNode node, String field, Instant fallback) {
        String value = JiraClient.text(node, field);
        try {
            return value == null ? fallback : OffsetDateTime.parse(value, JIRA_TIME).toInstant();
        } catch (DateTimeException e) {
            throw MigrationStageException.permanent(JiraCodes.INVALID_RESPONSE);
        }
    }

    /** 작업일은 적은 사람의 날짜를 따른다 — UTC로 옮기면 하루가 밀린다. */
    private static LocalDate day(JsonNode node, String field, Instant fallback) {
        String value = JiraClient.text(node, field);
        return value != null && value.length() >= 10 ? parseDay(value.substring(0, 10))
                : LocalDate.ofInstant(fallback, java.time.ZoneOffset.UTC);
    }

    private static LocalDate date(JsonNode node, String field) {
        String value = JiraClient.text(node, field);
        return value == null ? null : parseDay(value);
    }

    private static LocalDate parseDay(String value) {
        try {
            return LocalDate.parse(value);
        } catch (DateTimeException e) {
            throw MigrationStageException.permanent(JiraCodes.INVALID_RESPONSE);
        }
    }

    static String human(long bytes) {
        return bytes >= 1L << 30 ? String.format("%.1fGB", bytes / (double) (1L << 30))
                : bytes >= 1L << 20 ? String.format("%.1fMB", bytes / (double) (1L << 20)) : Math.max(1, bytes >> 10) + "KB";
    }

    private static String fieldName(String field) {
        return switch (field) {
            case "title" -> "제목";
            case "description" -> "설명";
            case "type" -> "타입";
            case "status" -> "상태";
            case "priority" -> "우선순위";
            case "assigneeId" -> "담당자";
            case "dueDate" -> "마감일";
            case "estimateHours" -> "예상 시간";
            case "labels" -> "라벨";
            case "componentIds" -> "컴포넌트";
            case "fixVersionId" -> "수정 버전";
            default -> field;
        };
    }
}
