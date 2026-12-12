package com.platform.migrationservice.jira;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * WorkTrack(alm-backend) 내부 import API 호출. 계약 예시는 {@code src/test/resources/fixtures/alm-import-api}로
 * alm-backend와 같은 파일을 쓴다.
 */
@Component
public class AlmImportClient {

    record NamedId(String id, String name) {
    }

    record StatusInfo(String id, String name, String kind) {
    }

    record LinkTypeInfo(String id, String name, String outward, String inward) {
    }

    record ProjectInfo(long id, String key, String name, long issueCount, long lastIssueNumber, List<NamedId> types,
                       List<StatusInfo> statuses, Map<String, List<String>> statusIdsByType, List<NamedId> priorities,
                       List<LinkTypeInfo> linkTypes, List<String> resolutions, long maxAttachmentBytes,
                       Long storageFreeBytes) {
    }

    record Taken(long number, String key, String importKey) {
    }

    record Imported(String importKey, long issueId) {
    }

    record KeyCheck(List<Taken> taken, List<Imported> imported) {
    }

    record FixVersion(String name, boolean released, boolean archived, LocalDate releaseDate) {
    }

    record Issue(long number, String title, String description, String type, String status, String priority,
                 Long assigneeId, long reporterId, String reporterName, String sourceUrl, LocalDate dueDate,
                 BigDecimal estimateHours, List<String> labels, String resolution, Instant resolvedAt,
                 List<String> components, FixVersion fixVersion, Instant createdAt, Instant updatedAt) {
        Issue withDescription(String html) {
            return new Issue(number, title, html, type, status, priority, assigneeId, reporterId, reporterName, sourceUrl,
                    dueDate, estimateHours, labels, resolution, resolvedAt, components, fixVersion, createdAt, updatedAt);
        }
    }

    record IssueResult(String outcome, long issueId, String key, List<String> keptFields) {
        /** 사람이 지웠거나 보관했다 — 더 건드리지 않는다. */
        boolean gone() {
            return "DELETED".equals(outcome) || "ARCHIVED".equals(outcome);
        }
    }

    record Comment(String importKey, long authorId, String authorName, String body, Instant createdAt, Instant updatedAt) {
    }

    record Worklog(String importKey, long authorId, String authorName, BigDecimal hours, String comment,
                   LocalDate workedOn, Instant createdAt) {
    }

    record ItemResult(String importKey, String outcome, long targetId) {
    }

    record Items(List<ItemResult> items) {
    }

    record Attachment(String outcome, long attachmentId, String filename, String contentType, long sizeBytes,
                      String sha256, boolean inlineImage) {
    }

    record AttachmentMap(Map<String, Attachment> items) {
    }

    record Parent(String childKey, String parentKey) {
    }

    record Link(String importKey, String sourceKey, String targetKey, String type) {
    }

    record ParentResult(String childKey, String outcome) {
    }

    record LinkResult(String importKey, String outcome) {
    }

    record Relations(List<ParentResult> parents, List<LinkResult> links) {
    }

    record Missing(long issues, long comments, long attachments) {
    }

    record Stats(long issues, long comments, long attachments, long attachmentBytes, long worklogs, long links,
                 long watchers, Missing missing) {
    }

    record KeysRequest(List<Long> numbers, List<String> importKeys) {
    }

    record CommentsRequest(List<Comment> items) {
    }

    record WorklogsRequest(List<Worklog> items) {
    }

    record WatchersRequest(List<Long> userIds) {
    }

    record LookupRequest(List<String> importKeys) {
    }

    record RelationsRequest(List<Parent> parents, List<Link> links) {
    }

    record CompleteRequest(String runId, long issues, long comments, long attachments, long failed) {
    }

    /** 보낼 첨부 하나. content는 부를 때마다 처음부터 읽는 스트림을 준다. */
    record Upload(String importKey, String filename, long size, String sha256, long authorId, String authorName,
                  Instant createdAt, Supplier<InputStream> content) {
    }

    /** 한 실행의 호출 문맥 — 대상 프로젝트·실행한 사람·원본. */
    record Scope(long projectId, long actorId, String source) {
    }

    /** ALM이 이유를 말한 거부. detail은 우리 서비스의 오류 문구라 기록에 남겨도 된다. */
    static final class RejectedException extends MigrationStageException {
        private final String detail;

        RejectedException(String code, String detail) {
            super(code, false);
            this.detail = detail;
        }

        String detail() {
            return detail;
        }
    }

    static ObjectMapper mapper() {
        return new ObjectMapper().registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    private final JiraImportProperties properties;
    private final ObjectMapper json = mapper();
    private final HttpClient http;

    public AlmImportClient(JiraImportProperties properties) {
        this.properties = properties;
        this.http = HttpClient.newBuilder().connectTimeout(properties.almConnectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    boolean configured() {
        return !properties.almToken().isEmpty();
    }

    ProjectInfo project(long projectId) {
        return call(request(projectId, "").GET(), ProjectInfo.class);
    }

    KeyCheck checkKeys(long projectId, List<Long> numbers, List<String> importKeys) {
        return call(body(request(projectId, "/issue-keys"), "POST", new KeysRequest(numbers, importKeys)), KeyCheck.class);
    }

    IssueResult putIssue(Scope scope, String importKey, Issue issue) {
        return call(body(scoped(scope, "/issues", importKey), "PUT", issue), IssueResult.class);
    }

    Items putComments(Scope scope, long issueId, List<Comment> items) {
        return call(body(scoped(scope, "/issues/" + issueId + "/comments", null), "PUT", new CommentsRequest(items)),
                Items.class);
    }

    Items putWorklogs(Scope scope, long issueId, List<Worklog> items) {
        return call(body(scoped(scope, "/issues/" + issueId + "/worklogs", null), "PUT", new WorklogsRequest(items)),
                Items.class);
    }

    void putWatchers(Scope scope, long issueId, String importKey, List<Long> userIds) {
        call(body(scoped(scope, "/issues/" + issueId + "/watchers", importKey), "PUT", new WatchersRequest(userIds)), null);
    }

    /** 이미 옮긴 첨부 — 있으면 다시 내려받지 않는다. */
    Map<String, Attachment> findAttachments(long projectId, List<String> importKeys) {
        return call(body(request(projectId, "/attachments/lookup"), "POST", new LookupRequest(importKeys)),
                AttachmentMap.class).items();
    }

    /** 파일을 흘려 보낸다. 응답을 기다리는 시간은 크기만큼 늘린다(초당 1MiB 기준). */
    Attachment putAttachment(Scope scope, long issueId, Upload upload) {
        HttpRequest.Builder request = scoped(scope, "/issues/" + issueId + "/attachments", upload.importKey())
                .timeout(properties.almRequestTimeout().plus(Duration.ofSeconds(upload.size() >> 20)))
                .header("Content-Type", "application/octet-stream")
                .header("X-Content-Sha256", upload.sha256())
                .header("X-Filename", JiraClient.encode(upload.filename()))
                .header("X-Author-Id", String.valueOf(upload.authorId()))
                .header("X-Created-At", upload.createdAt().toString())
                .PUT(HttpRequest.BodyPublishers.fromPublisher(
                        HttpRequest.BodyPublishers.ofInputStream(upload.content()), upload.size()));
        if (upload.authorName() != null) {
            request.header("X-Author-Name", JiraClient.encode(upload.authorName()));
        }
        return call(request, Attachment.class);
    }

    Relations putRelations(Scope scope, List<Parent> parents, List<Link> links) {
        return call(body(scoped(scope, "/relations", null), "PUT", new RelationsRequest(parents, links)), Relations.class);
    }

    Stats stats(Scope scope) {
        return call(request(scope.projectId(), "/stats?source=" + JiraClient.encode(scope.source())).GET(), Stats.class);
    }

    void complete(Scope scope, CompleteRequest request) {
        call(body(scoped(scope, "/complete", null), "POST", request), null);
    }

    private HttpRequest.Builder request(long projectId, String path) {
        String base = properties.almBaseUri().toString().replaceFirst("/+$", "");
        return HttpRequest.newBuilder(URI.create(base + "/internal/alm/import/projects/" + projectId + path))
                .timeout(properties.almRequestTimeout())
                .header("X-Internal-Token", properties.almToken()).header("Accept", "application/json");
    }

    private HttpRequest.Builder scoped(Scope scope, String path, String importKey) {
        HttpRequest.Builder builder = request(scope.projectId(), path)
                .header("X-Actor-Id", String.valueOf(scope.actorId())).header("X-Import-Source", scope.source());
        return importKey == null ? builder : builder.header("X-Import-Key", importKey);
    }

    private HttpRequest.Builder body(HttpRequest.Builder builder, String method, Object value) {
        try {
            return builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(value)));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private <T> T call(HttpRequest.Builder request, Class<T> type) {
        if (!configured()) {
            throw MigrationStageException.permanent(JiraCodes.ALM_AUTH);
        }
        HttpResponse<byte[]> response;
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw MigrationStageException.retryable(JiraCodes.ALM_UNAVAILABLE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw MigrationStageException.retryable(JiraCodes.ALM_UNAVAILABLE);
        }
        int status = response.statusCode();
        if (status / 100 == 2) {
            try {
                return type == null ? null : json.readValue(response.body(), type);
            } catch (IOException e) {
                throw MigrationStageException.permanent(JiraCodes.ALM_REJECTED);
            }
        }
        if (status == 429 || status >= 500) {
            throw MigrationStageException.retryable(JiraCodes.ALM_UNAVAILABLE);
        }
        String detail = message(response.body());
        throw switch (status) {
            case 401, 403 -> MigrationStageException.permanent(JiraCodes.ALM_AUTH);
            case 404 -> new RejectedException(JiraCodes.ALM_TARGET_GONE, detail);
            case 409 -> new RejectedException(detail.contains("이슈 키") ? JiraCodes.KEY_CONFLICT
                    : JiraCodes.ALM_TARGET_GONE, detail);
            case 413 -> new RejectedException(JiraCodes.ALM_TOO_LARGE, detail);
            // 내려받은 파일이 전송 중에 달라졌다 — 다시 보내면 된다
            case 422 -> MigrationStageException.retryable(JiraCodes.ALM_INTEGRITY);
            default -> new RejectedException(JiraCodes.ALM_REJECTED, detail);
        };
    }

    private String message(byte[] body) {
        try {
            JsonNode node = json.readTree(body);
            String text = node == null ? "" : node.path("error").asText("");
            return text.length() > 300 ? text.substring(0, 300) : text;
        } catch (IOException e) {
            return "";
        }
    }
}
