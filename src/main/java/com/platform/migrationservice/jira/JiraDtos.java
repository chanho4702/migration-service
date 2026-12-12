package com.platform.migrationservice.jira;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 화면이 쓰는 요청·응답. 토큰은 요청으로만 들어오고 어떤 응답에도 실리지 않는다. */
public final class JiraDtos {

    private JiraDtos() {
    }

    /** kind CLOUD면 email이 필요하다. token은 클라우드 API 토큰 또는 설치형 개인 액세스 토큰. */
    public record JiraSource(@NotNull(message = "Jira 종류(CLOUD 또는 DC)를 고르세요") JiraKind kind,
                             @NotBlank(message = "원본 Jira 주소를 입력하세요") String baseUrl, String email,
                             @NotBlank(message = "토큰을 입력하세요") String token) {
        @Override
        public String toString() {
            return "JiraSource[kind=" + kind + ", token=***]";
        }
    }

    /** projectKey를 비우면 고를 수 있는 프로젝트 목록을 돌려준다. */
    public record JiraProbeRequest(@NotNull(message = "원본 정보가 필요합니다") @Valid JiraSource source,
                                   @Size(max = 64, message = "프로젝트 키가 너무 깁니다") String projectKey) {
    }

    public record JiraProject(String id, String key, String name) {
    }

    /** account는 토큰 주인의 표시 이름. issueCount는 이 계정에 보이는 수(클라우드는 어림수). */
    public record JiraProbeResponse(String account, JiraProject project, Long issueCount, List<JiraProject> projects) {
    }

    /** 비운 값은 그대로 둔다. 새 작업의 기본은 댓글·첨부·작업 기록·감시자 켜짐, 보안 수준이 걸린 이슈 꺼짐. */
    public record JiraOptions(Boolean comments, Boolean attachments, Boolean worklogs, Boolean watchers,
                              Boolean securedIssues) {
        JiraImportStore.Options over(JiraImportStore.Options before) {
            return new JiraImportStore.Options(or(comments, before.comments()), or(attachments, before.attachments()),
                    or(worklogs, before.worklogs()), or(watchers, before.watchers()),
                    or(securedIssues, before.securedIssues()), before.skipConflicts());
        }

        private static boolean or(Boolean value, boolean fallback) {
            return value == null ? fallback : value;
        }
    }

    public record JiraJobCreateRequest(@Size(max = 200, message = "작업 이름은 200자 이하여야 합니다") String name,
                                       @NotNull(message = "원본 정보가 필요합니다") @Valid JiraSource source,
                                       @NotBlank(message = "원본 프로젝트 키를 입력하세요")
                                       @Size(max = 64, message = "프로젝트 키가 너무 깁니다") String projectKey,
                                       Long targetProjectId, JiraOptions options) {
    }

    public record JiraTargetRequest(@NotNull(message = "대상 프로젝트를 고르세요") Long projectId) {
    }

    public record JiraCredentialsRequest(String email, @NotBlank(message = "토큰을 입력하세요") String token) {
        @Override
        public String toString() {
            return "JiraCredentialsRequest[***]";
        }
    }

    public record JiraTarget(long projectId, String key, String name) {
    }

    /** keepsKeys — 대상 프로젝트 키가 원본과 같아 이슈 키가 그대로인가(다르면 번호만 같다). */
    public record JiraJobResponse(long id, String name, String status, String phase, JiraKind sourceKind, String baseUrl,
                                  JiraProject sourceProject, boolean hasToken, JiraTarget target, boolean keepsKeys,
                                  JiraOptions options, int runNo, String runMode, JiraProgress progress,
                                  Map<String, Long> logCounts, String errorCode, String errorMessage, Instant retryAt,
                                  Instant createdAt, Instant runStartedAt, Instant syncedAt, Instant finishedAt) {
    }

    /** 이슈 수는 상태별, 나머지는 원본에 있다고 알려진 수와 옮긴 수. */
    public record JiraProgress(Long sourceTotal, long issues, long pending, long done, long partial, long failed,
                               long skipped, long comments, long commentsDone, long commentsSkipped, long attachments,
                               long attachmentBytes, long attachmentsDone, long attachmentsFailed, long worklogs,
                               long worklogsDone, long worklogsSkipped) {
    }

    /** exact면 이름이 같다. */
    public record JiraSuggestion(String target, String name, boolean exact) {
    }

    /** target: 우리 값 id, 사람은 구성원 id. "-"는 옮기지 않음(해결·링크 종류만). null은 아직 안 정함. */
    public record JiraValue(String kind, String sourceId, String name, String email, long uses, String target,
                            String targetName, String decidedBy, JiraSuggestion suggestion) {
    }

    public record JiraOption(String id, String name, String hint) {
    }

    /** undecided — 실행을 막는 값의 수(사람은 세지 않는다). */
    public record JiraValuesResponse(List<JiraValue> items, Map<String, List<JiraOption>> options, long undecided) {
    }

    public record JiraValueDecision(@NotBlank(message = "값 종류가 필요합니다") String kind,
                                    @NotBlank(message = "원본 값이 필요합니다") String sourceId, String target) {
    }

    public record JiraValuesRequest(@NotNull(message = "items가 필요합니다")
                                    @Size(min = 1, max = 500, message = "한 번에 1~500개를 보냅니다")
                                    List<@Valid JiraValueDecision> items) {
    }

    /** level: BLOCK(실행할 수 없음) · WARN · INFO · OK */
    public record JiraCheck(String code, String level, String message) {
    }

    public record JiraConflict(long number, String sourceKey, String targetKey) {
    }

    /** conflicts는 앞의 50개만, conflictCount는 전체 수. */
    public record JiraPreflightResponse(boolean blocked, List<JiraCheck> checks, long conflictCount,
                                        List<JiraConflict> conflicts) {
    }

    /** mode: FULL(전부) · DELTA(지난번 이후 바뀐 것과 실패한 것) · RETRY(실패한 것만). 비우면 처음은 FULL, 다음부터 DELTA. */
    public record JiraRunRequest(String mode, Boolean skipConflicts) {
    }

    public record JiraIssueItem(String sourceKey, String title, String status, String errorCode, String errorMessage,
                                Long targetIssueId, String targetKey, String sourceUrl, int comments, int commentsDone,
                                int attachments, int attachmentsDone, int attachmentsFailed) {
    }

    public record JiraIssuePage(List<JiraIssueItem> items, int page, int size, long total) {
    }

    public record JiraLogItem(long id, String severity, String code, String issueKey, String ref, String message,
                              String sourceUrl, Instant at) {
    }

    /** nextAfterId를 다음 요청의 afterId로 보낸다. null이면 끝. */
    public record JiraLogPage(List<JiraLogItem> items, Long nextAfterId) {
    }

    /**
     * source 원본 수 · imported 옮긴 수 · skipped 일부러 안 옮긴 수 · failed 못 옮긴 수 · target 실행이 끝났을 때
     * WorkTrack에 있던 수 · removedLater 옮긴 뒤 사람이 지운 수. target 이후는 한 번도 끝난 적이 없으면 null.
     */
    public record JiraReportLine(String what, long source, long imported, long skipped, long failed, Long target,
                                 Long removedLater) {
    }

    /** complete — 건너뛰거나 실패한 것 없이 원본 수와 같다. */
    public record JiraReportResponse(JiraJobResponse job, List<JiraReportLine> lines, boolean complete) {
    }
}
