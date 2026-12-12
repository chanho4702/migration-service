package com.platform.migrationservice.jira;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.common.error.ServiceUnavailableException;
import com.platform.migrationservice.migration.confluence.restriction.GrpcMigrationPrincipalResolver;
import com.platform.migrationservice.migration.secret.MigrationSecretCipher;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 한 번에 일감 하나를 집어 처리한다. 일감은 작업 단계(점검·훑기·관계·대조) 아니면 이슈 하나다.
 *
 * 실패를 셋으로 가른다. 기다리면 되는 것(속도 제한, 상대 서비스가 내려감)은 시도 횟수를 쓰지 않고 작업 전체를 쉬게 하고,
 * 사람이 고쳐야 하는 것(토큰 만료, 대상 프로젝트 보관)은 작업을 멈추고, 이슈 하나의 문제는 그 이슈만 실패로 남긴다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class JiraImportEngine {

    private static final Duration OUTAGE_WAIT = Duration.ofSeconds(30);
    private static final int RELATION_BATCH = 200;
    private static final Duration TARGET_TTL = Duration.ofSeconds(30);
    private static final DateTimeFormatter JQL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC);
    private static final Set<String> OUTAGE = Set.of(JiraCodes.ALM_UNAVAILABLE,
            GrpcMigrationPrincipalResolver.ORG_LOOKUP_UNAVAILABLE);
    /** 같은 실패가 모든 이슈에 되풀이될 오류 — 이슈를 하나씩 태우지 않고 멈춘다. */
    private static final Set<String> STOP = Set.of(JiraCodes.AUTH, JiraCodes.REDIRECT_REFUSED, JiraCodes.ALM_AUTH,
            JiraCodes.ALM_TARGET_GONE, JiraCodes.SECRET, JiraCodes.ORG_REJECTED);

    private final JiraImportStore store;
    private final JiraClient jira;
    private final AlmImportClient alm;
    private final JiraPeople people;
    private final JiraIssueImporter importer;
    private final JiraImportProperties properties;
    private final MigrationSecretCipher cipher;
    private final ObjectMapper json;

    /** 지금 이 노드가 처리 중인 점유. 하트비트가 늘린다. */
    private final Set<UUID> held = ConcurrentHashMap.newKeySet();

    private record Target(AlmImportClient.ProjectInfo project, Instant readAt) {
    }

    private final Map<Long, Target> targets = new ConcurrentHashMap<>();

    /** 대상 프로젝트 정보. WorkTrack이 이슈 수까지 세어 주는 값이라 이슈마다 묻지 않는다 — 틀린 값은 쓸 때 WorkTrack이 거부한다. */
    private AlmImportClient.ProjectInfo target(JiraImportStore.Job job) {
        Target known = targets.get(job.id());
        if (known == null || known.readAt().isBefore(Instant.now().minus(TARGET_TTL))) {
            known = new Target(alm.project(job.targetProjectId()), Instant.now());
            targets.put(job.id(), known);
        }
        return known.project();
    }

    /** @return 한 일이 있으면 true */
    public boolean tick() {
        store.closeIssuePhase();
        Optional<JiraImportStore.Job> step = store.claimStep(properties.lease());
        if (step.isPresent()) {
            hold(step.get().leaseToken(), () -> step(step.get()));
            return true;
        }
        Optional<JiraImportStore.IssueRow> issue = store.claimIssue(properties.lease());
        issue.ifPresent(row -> hold(row.claimToken(), () -> issue(row)));
        return issue.isPresent();
    }

    void heartbeat() {
        held.forEach(token -> store.extend(token, properties.lease()));
    }

    private void hold(UUID token, Runnable work) {
        held.add(token);
        try {
            work.run();
        } finally {
            held.remove(token);
        }
    }

    JiraCredentials credentials(JiraImportStore.Job job) {
        if (job.token() == null) {
            throw MigrationStageException.permanent(JiraCodes.AUTH);
        }
        try {
            return new JiraCredentials(job.kind(), job.baseUrl(), job.email(), cipher.decrypt(job.token()), true);
        } catch (RuntimeException e) {
            throw MigrationStageException.permanent(JiraCodes.SECRET);
        }
    }

    // -- 작업 단계 -------------------------------------------------------

    private void step(JiraImportStore.Job job) {
        try {
            switch (job.phase()) {
                case "ANALYZE", "SCAN" -> scan(job);
                case "RELATIONS" -> relations(job);
                case "VERIFY" -> verify(job);
                default -> throw new IllegalStateException("unexpected phase " + job.phase());
            }
        } catch (RuntimeException e) {
            stepFailed(job, e);
        }
    }

    private void stepFailed(JiraImportStore.Job job, RuntimeException e) {
        Failure f = Failure.of(e, job.attempts());
        if (f.unexpected) {
            log.error("Jira 이관 단계 오류: job={} phase={}", job.id(), job.phase(), e);
        } else {
            log.warn("Jira 이관 단계 실패: job={} phase={} code={}", job.id(), job.phase(), f.code);
        }
        if (f.waits) {
            store.releaseStep(job, f.pause, f.code, false);
        } else if (f.retryable && job.attempts() + 1 < properties.maxAttempts()) {
            store.releaseStep(job, f.pause, f.code, true);
        } else {
            // 실행 중이었다면 멈춰 두고 고친 뒤 이어서 하게 한다. 점검은 다시 누르면 된다
            store.stopByStep(job, job.status().equals("RUNNING") ? "PAUSED" : "FAILED", f.code);
        }
    }

    private void scan(JiraImportStore.Job job) {
        if (!JiraImportStore.SCAN_DONE.equals(job.scanCursor())) {
            JiraCredentials credentials = credentials(job);
            String jql = job.scanJql();
            String cursor = job.scanCursor();
            if (jql == null) {
                jql = jql(job);
                store.startScan(job, jql, job.phase().equals("ANALYZE") ? total(credentials, jql) : null);
            }
            JiraClient.SearchPage page;
            try {
                page = page(credentials, jql, cursor);
            } catch (MigrationStageException e) {
                // 클라우드의 다음 페이지 토큰은 7일이면 만료된다. 그때만 처음부터 다시 훑는다(이미 넣은 것은 겹치지 않는다)
                if (cursor != null && e.getCode().equals(JiraCodes.BAD_REQUEST) && job.scanStartedAt() != null
                        && job.scanStartedAt().isBefore(Instant.now().minus(Duration.ofDays(6)))) {
                    store.restartScan(job);
                    return;
                }
                throw e;
            }
            String next = page.next();
            if (next != null && next.equals(cursor)) {
                // 같은 자리를 되돌려주는 사이트가 있다는 보고가 있다. 무한히 돌지 않고 끝내되 빠졌을 수 있음을 남긴다
                store.log(job.id(), "WARN", "SCAN_REPEATED_PAGE", "", "",
                        "원본 검색이 같은 페이지를 되풀이해 목록 읽기를 멈췄습니다 — 빠진 이슈가 있을 수 있습니다", null);
                next = null;
            }
            List<JiraImportStore.Scanned> issues = new ArrayList<>();
            List<JiraImportStore.Value> values = new ArrayList<>();
            for (JsonNode issue : page.issues()) {
                issues.add(JiraScan.issue(issue));
                values.addAll(JiraScan.values(issue));
            }
            if (store.saveScan(job, issues, values, next)) {
                store.releaseStep(job, Duration.ZERO, null, false);
            }
            return;
        }
        if (people.lookUpNext(job.id())) {
            store.releaseStep(job, Duration.ZERO, null, false);
            return;
        }
        boolean analyzing = job.phase().equals("ANALYZE");
        if (analyzing) {
            hiddenIssues(job);
        }
        store.advance(job, analyzing ? "READY" : "RUNNING", analyzing ? "ANALYZE" : "ISSUES", true);
    }

    private static String jql(JiraImportStore.Job job) {
        String jql = "project = \"" + job.projectKey() + "\"";
        if (job.phase().equals("SCAN") && "DELTA".equals(job.runMode()) && job.syncedAt() != null) {
            // 훑는 동안 같은 조건이어야 쪽 사이에서 이슈가 새지 않는다 — 상대 시각("-30m")은 요청마다 움직인다. 절대 시각은
            // 토큰 주인의 시간대로 읽히는데 그 시간대를 알 길이 없어, 가장 늦은 시간대(UTC-12)로 읽혀도 기준보다 이르게 적는다.
            // 시계 차이로 10분을 더 본다. 많게는 하루치를 더 훑지만, 수정 시각이 그대로인 이슈는 원장이 다시 집지 않는다
            jql += " AND updated >= \"" + JQL_TIME.format(job.syncedAt().minus(Duration.ofHours(12)).minus(Duration.ofMinutes(10))) + "\"";
        }
        return jql + " ORDER BY key ASC";
    }

    /** 응답이 너무 크면 묶음을 줄여 다시 받는다. */
    private JiraClient.SearchPage page(JiraCredentials credentials, String jql, String cursor) {
        for (int size = properties.pageSize(); ; size = Math.max(1, size / 5)) {
            try {
                return jira.search(credentials, jql, cursor, size);
            } catch (MigrationStageException e) {
                if (!e.getCode().equals(JiraCodes.RESPONSE_TOO_LARGE) || size == 1) {
                    throw e;
                }
            }
        }
    }

    /** 총계는 대조용이다. 못 얻어도 점검은 계속한다. */
    private Long total(JiraCredentials credentials, String jql) {
        try {
            return jira.count(credentials, jql.replace(" ORDER BY key ASC", ""));
        } catch (MigrationStageException e) {
            if (e.getKind() != MigrationStageException.Kind.PERMANENT || STOP.contains(e.getCode())) {
                throw e;
            }
            return null;
        }
    }

    /** 원본이 말한 수보다 적게 받았거나 번호가 비면 알린다 — 권한이 모자라 안 보이는 이슈는 오류 없이 빠진다. */
    private void hiddenIssues(JiraImportStore.Job job) {
        store.clearLog(job.id(), "SOURCE_");
        JiraImportStore.Totals totals = store.totals(job.id());
        Long expected = store.job(job.id()).map(JiraImportStore.Job::sourceTotal).orElse(null);
        if (expected != null && expected > totals.issues()) {
            store.log(job.id(), "WARN", "SOURCE_FEWER_ISSUES", "", "", "원본은 이슈가 " + expected + "개라고 했지만 "
                    + totals.issues() + "개만 받았습니다", null);
        }
        long gaps = totals.issues() == 0 ? 0 : totals.maxNumber() - totals.issues();
        if (gaps > 0) {
            store.log(job.id(), "WARN", "SOURCE_NUMBER_GAPS", "", "", "1번부터 " + totals.maxNumber() + "번 가운데 "
                    + gaps + "개 번호가 없습니다 — 지웠거나 옮겼거나, 이 계정에 안 보이는 이슈입니다", null);
        }
    }

    private void relations(JiraImportStore.Job job) {
        List<JiraImportStore.Relation> open = store.openRelations(job.id(), RELATION_BATCH);
        if (open.isEmpty()) {
            store.advance(job, "RUNNING", "VERIFY", false);
            return;
        }
        List<String> keys = open.stream().flatMap(r -> java.util.stream.Stream.of(r.fromKey(), r.toKey())).distinct().toList();
        Map<String, String> ids = store.sourceIds(job.id(), keys);
        List<AlmImportClient.Parent> parents = new ArrayList<>();
        List<AlmImportClient.Link> links = new ArrayList<>();
        Map<String, JiraImportStore.Relation> sent = new java.util.HashMap<>();
        for (JiraImportStore.Relation r : open) {
            String from = ids.get(r.fromKey());
            String to = ids.get(r.toKey());
            if (from == null || to == null) {
                close(job, r, "MISSING");
                continue;
            }
            String fromKey = job.importKey("issue", from);
            String toKey = job.importKey("issue", to);
            if (r.kind().equals("PARENT")) {
                parents.add(new AlmImportClient.Parent(fromKey, toKey));
                sent.put(fromKey, r);
                continue;
            }
            String type = linkType(job, r.linkType());
            if (type == null) {
                close(job, r, "SKIPPED");
                continue;
            }
            String linkKey = job.importKey("link", r.sourceId());
            links.add(new AlmImportClient.Link(linkKey, fromKey, toKey, type));
            sent.put(linkKey, r);
        }
        if (!sent.isEmpty()) {
            AlmImportClient.Relations result = alm.putRelations(scope(job), parents, links);
            result.parents().forEach(p -> close(job, sent.get(p.childKey()), p.outcome()));
            result.links().forEach(l -> close(job, sent.get(l.importKey()), l.outcome()));
        }
        store.releaseStep(job, Duration.ZERO, null, false);
    }

    private String linkType(JiraImportStore.Job job, String sourceId) {
        JiraImportStore.Value value = store.value(job.id(), "LINK_TYPE", sourceId).orElse(null);
        if (value == null || value.target() == null) {
            JiraValueMatcher.Suggestion same = value == null ? null
                    : JiraValueMatcher.suggest(value, target(job));
            return same != null && same.exact() ? same.target() : null;
        }
        return value.target().equals(JiraValueMatcher.SKIP) ? null : value.target();
    }

    private void close(JiraImportStore.Job job, JiraImportStore.Relation r, String outcome) {
        if (r == null) {
            return;
        }
        store.closeRelation(job.id(), r, outcome);
        String what = r.kind().equals("PARENT") ? "상위 이슈" : "이슈 링크";
        String reason = switch (outcome) {
            case "MISSING" -> "한쪽 이슈를 가져오지 않았습니다";
            case "REJECTED" -> "WorkTrack에서 만들 수 없는 관계입니다";
            case "SKIPPED" -> "링크 종류를 짝짓지 않았거나 옮기지 않기로 했습니다";
            default -> null;
        };
        store.clearRelationLog(job.id(), r.fromKey(), r.sourceId());
        if (reason != null) {
            store.log(job.id(), "WARN", "RELATION_" + outcome, r.fromKey(), r.sourceId(),
                    what + " " + r.fromKey() + " → " + r.toKey() + " 을(를) 잇지 못했습니다 — " + reason, job.issueUrl(r.fromKey()));
        }
    }

    private void verify(JiraImportStore.Job job) {
        AlmImportClient.Stats stats = alm.stats(scope(job));
        JiraImportStore.Totals t = store.totals(job.id());
        store.clearLog(job.id(), "VERIFY_");
        store.clearLog(job.id(), "USER_UNMAPPED");
        for (JiraImportStore.Value v : store.values(job.id())) {
            if (v.kind().equals("USER") && v.target() == null) {
                store.log(job.id(), "WARN", "USER_UNMAPPED", "", v.sourceId(), "'" + v.name()
                        + "'을(를) 짝짓지 않아 글쓴이 이름만 남겼습니다", null);
            }
        }
        shortfall(job, "이슈", t.done() + t.partial(), stats.issues() + stats.missing().issues());
        shortfall(job, "댓글", t.commentsDone(), stats.comments() + stats.missing().comments());
        shortfall(job, "첨부", t.attachmentsDone(), stats.attachments() + stats.missing().attachments());
        notes(job);
        long failed = t.failed() + t.partial();
        alm.complete(scope(job), new AlmImportClient.CompleteRequest("jira-" + job.id() + "-" + job.runNo(),
                t.done() + t.partial(), t.commentsDone(), t.attachmentsDone(), failed));
        Map<String, Long> logs = store.logCounts(job.id());
        String status = t.issues() > 0 && t.failed() == t.issues() ? "FAILED"
                : failed > 0 || logs.get("ERROR") > 0 || logs.get("WARN") > 0 ? "COMPLETED_WITH_WARNINGS" : "COMPLETED";
        try {
            if (store.finish(job, status, json.writeValueAsString(stats))) {
                log.info("Jira 이관을 마쳤다: job={} status={} issues={} comments={} attachments={} failed={}", job.id(),
                        status, t.done() + t.partial(), t.commentsDone(), t.attachmentsDone(), failed);
            }
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private void shortfall(JiraImportStore.Job job, String what, long sent, long found) {
        if (found < sent) {
            store.log(job.id(), "ERROR", "VERIFY_SHORTFALL", "", what, what + " " + sent + "개를 보냈는데 WorkTrack에는 "
                    + found + "개만 있습니다", null);
        }
    }

    /** 원본에 있어도 읽지 않는 것 — 값이 있는지 확인하지 않으니 늘 적는다. */
    private void notes(JiraImportStore.Job job) {
        store.log(job.id(), "INFO", "NOT_IMPORTED", "", "history", "변경 이력과 상태 전환 기록은 옮기지 않습니다", null);
        store.log(job.id(), "INFO", "NOT_IMPORTED", "", "votes", "투표와 댓글 반응은 옮기지 않습니다", null);
        store.log(job.id(), "INFO", "NOT_IMPORTED", "", "remote-links", "외부 링크(웹 링크·컨플루언스 문서 연결)는 옮기지 않습니다", null);
        store.log(job.id(), "INFO", "NOT_IMPORTED", "", "settings", "워크플로·화면·권한·자동화 규칙·보드는 옮기지 않습니다", null);
    }

    static AlmImportClient.Scope scope(JiraImportStore.Job job) {
        return new AlmImportClient.Scope(job.targetProjectId(), job.runBy(), job.source());
    }

    // -- 이슈 -----------------------------------------------------------

    private void issue(JiraImportStore.IssueRow row) {
        JiraImportStore.Job job = store.job(row.jobId()).orElse(null);
        if (job == null || !job.status().equals("RUNNING")) {
            return; // 멈추기가 점유를 이미 풀었다
        }
        try {
            JiraIssueImporter.Result result = importer.run(job, credentials(job), target(job), row,
                    () -> store.holds(row));
            if (store.finishIssue(row, result.status(), result.errorCode(), result.targetId(), result.targetKey(),
                    result.counts()) && job.errorCode() != null) {
                store.clearJobError(job.id());
            }
        } catch (JiraIssueImporter.AbandonedException e) {
            log.info("Jira 이관 이슈 처리를 그만뒀다(멈춤 또는 점유 상실): job={} issue={}", job.id(), row.id());
        } catch (RuntimeException e) {
            issueFailed(job, row, e);
        }
    }

    private void issueFailed(JiraImportStore.Job job, JiraImportStore.IssueRow row, RuntimeException e) {
        Failure f = Failure.of(e, row.attempts());
        if (f.unexpected) {
            log.error("Jira 이관 이슈 오류: job={} issue={}", job.id(), row.id(), e);
        }
        if (f.waits) {
            store.retryIssue(row, f.pause, f.code, false, true);
            return;
        }
        if (STOP.contains(f.code)) {
            log.warn("Jira 이관을 멈춘다: job={} code={}", job.id(), f.code);
            store.stopByIssue(row, f.code);
            return;
        }
        if (f.retryable && row.attempts() + 1 < properties.maxAttempts()) {
            store.retryIssue(row, f.pause, f.code, true, false);
            return;
        }
        if (store.finishIssue(row, "FAILED", f.code, null, null, row.counts())) {
            store.log(job.id(), "ERROR", "ISSUE_FAILED", row.sourceKey(), "",
                    f.detail == null || f.detail.isBlank() ? JiraCodes.text(f.code) : f.detail, job.issueUrl(row.sourceKey()));
        }
    }

    /** waits: 시도 횟수를 쓰지 않고 작업 전체를 쉬게 한다. */
    private record Failure(String code, String detail, boolean waits, boolean retryable, boolean unexpected, Duration pause) {

        static Failure of(RuntimeException e, int attempts) {
            if (e instanceof ServiceUnavailableException) {
                return new Failure(GrpcMigrationPrincipalResolver.ORG_LOOKUP_UNAVAILABLE, null, true, true, false, OUTAGE_WAIT);
            }
            Duration backoff = Duration.ofSeconds(Math.min(600, 15L << Math.min(attempts, 6)));
            if (e instanceof MigrationStageException stage) {
                boolean waits = stage.isDeferral() || OUTAGE.contains(stage.getCode());
                Duration wait = stage.getRetryAfter() != null ? stage.getRetryAfter() : waits ? OUTAGE_WAIT : backoff;
                return new Failure(stage.getCode(), stage instanceof AlmImportClient.RejectedException r ? r.detail() : null,
                        waits, stage.isRetryable(), false, wait);
            }
            return new Failure(JiraCodes.INTERNAL, null, false, true, true, backoff);
        }
    }
}
