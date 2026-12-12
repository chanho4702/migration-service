package com.platform.migrationservice.jira;

import com.platform.migrationservice.config.ApiFailures;
import com.platform.migrationservice.jira.JiraDtos.JiraCredentialsRequest;
import com.platform.migrationservice.jira.JiraDtos.JiraIssuePage;
import com.platform.migrationservice.jira.JiraDtos.JiraJobCreateRequest;
import com.platform.migrationservice.jira.JiraDtos.JiraJobResponse;
import com.platform.migrationservice.jira.JiraDtos.JiraLogPage;
import com.platform.migrationservice.jira.JiraDtos.JiraOptions;
import com.platform.migrationservice.jira.JiraDtos.JiraPreflightResponse;
import com.platform.migrationservice.jira.JiraDtos.JiraProbeRequest;
import com.platform.migrationservice.jira.JiraDtos.JiraProbeResponse;
import com.platform.migrationservice.jira.JiraDtos.JiraReportResponse;
import com.platform.migrationservice.jira.JiraDtos.JiraRunRequest;
import com.platform.migrationservice.jira.JiraDtos.JiraTargetRequest;
import com.platform.migrationservice.jira.JiraDtos.JiraValuesRequest;
import com.platform.migrationservice.jira.JiraDtos.JiraValuesResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;

import static com.platform.migrationservice.config.JwtPrincipal.userId;

@Tag(name = "Jira imports", description = """
        Jira Cloud·Data Center의 프로젝트 하나를 WorkTrack 프로젝트로 옮긴다 — 이슈·댓글·첨부·작업 기록·링크.
        모든 호출은 전역 관리자만 할 수 있다.""")
@RestController
@RequestMapping("/api/migration/jira")
@RequiredArgsConstructor
public class JiraImportController {

    private final JiraImportService service;

    @Operation(summary = "원본 Jira에 연결해 본다 — 프로젝트 키를 비우면 고를 수 있는 프로젝트 목록을 준다")
    @PostMapping("/probe")
    public JiraProbeResponse probe(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody JiraProbeRequest request) {
        return service.probe(userId(jwt), request);
    }

    @Operation(summary = "Jira 이관 작업을 만들고 원본 점검을 시작한다")
    @ApiFailures("409")
    @PostMapping("/jobs")
    @ResponseStatus(HttpStatus.CREATED)
    public JiraJobResponse create(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody JiraJobCreateRequest request) {
        return service.create(userId(jwt), request);
    }

    @Operation(summary = "Jira 이관 작업 목록을 최신순으로 조회한다")
    @GetMapping("/jobs")
    public List<JiraJobResponse> list(@AuthenticationPrincipal Jwt jwt) {
        return service.list(userId(jwt));
    }

    @Operation(summary = "Jira 이관 작업의 상태와 진행 수를 조회한다")
    @GetMapping("/jobs/{jobId}")
    public JiraJobResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId) {
        return service.get(userId(jwt), jobId);
    }

    @Operation(summary = "Jira 이관 작업 기록을 지운다 — 이미 옮긴 이슈는 그대로 남는다")
    @ApiFailures("409")
    @DeleteMapping("/jobs/{jobId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId) {
        service.delete(userId(jwt), jobId);
    }

    @Operation(summary = "원본 점검을 다시 한다 — 아직 한 번도 실행하지 않은 작업만")
    @ApiFailures("409")
    @PostMapping("/jobs/{jobId}/analyze")
    public JiraJobResponse analyze(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId) {
        return service.analyze(userId(jwt), jobId);
    }

    @Operation(summary = "가져올 대상 WorkTrack 프로젝트를 정한다")
    @ApiFailures("409")
    @PutMapping("/jobs/{jobId}/target")
    public JiraJobResponse target(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
                                  @Valid @RequestBody JiraTargetRequest request) {
        return service.setTarget(userId(jwt), jobId, request.projectId());
    }

    @Operation(summary = "원본 토큰을 다시 넣는다 — 작업이 끝나면 토큰을 지우므로 다시 실행하기 전에 필요하다")
    @ApiFailures("409")
    @PutMapping("/jobs/{jobId}/credentials")
    public JiraJobResponse credentials(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
                                       @Valid @RequestBody JiraCredentialsRequest request) {
        return service.replaceCredentials(userId(jwt), jobId, request);
    }

    @Operation(summary = "댓글·첨부·작업 기록·감시자·보안 이슈를 가져올지 정한다")
    @ApiFailures("409")
    @PutMapping("/jobs/{jobId}/options")
    public JiraJobResponse options(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
                                   @Valid @RequestBody JiraOptions request) {
        return service.setOptions(userId(jwt), jobId, request);
    }

    @Operation(summary = "짝지을 원본 값과 추천, 고를 수 있는 우리 값을 조회한다")
    @ApiFailures("409")
    @GetMapping("/jobs/{jobId}/values")
    public JiraValuesResponse values(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId) {
        return service.values(userId(jwt), jobId);
    }

    @Operation(summary = "원본 값을 우리 값이나 구성원과 짝짓는다")
    @ApiFailures("409")
    @PutMapping("/jobs/{jobId}/values")
    public JiraValuesResponse decide(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
                                     @Valid @RequestBody JiraValuesRequest request) {
        return service.decide(userId(jwt), jobId, request);
    }

    @Operation(summary = "실행해도 되는지 확인한다 — 키 충돌·안 짝지은 값·저장 공간·안 보이는 이슈")
    @GetMapping("/jobs/{jobId}/preflight")
    public JiraPreflightResponse preflight(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId) {
        return service.preflight(userId(jwt), jobId);
    }

    @Operation(summary = "가져오기를 시작한다 — 처음은 전부, 다음부터는 바뀐 것만")
    @ApiFailures("409")
    @PostMapping("/jobs/{jobId}/run")
    public JiraJobResponse run(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
                               @Valid @RequestBody JiraRunRequest request) {
        return service.run(userId(jwt), jobId, request);
    }

    @Operation(summary = "실행 중인 가져오기를 멈춘다")
    @ApiFailures("409")
    @PostMapping("/jobs/{jobId}/pause")
    public JiraJobResponse pause(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId) {
        return service.pause(userId(jwt), jobId);
    }

    @Operation(summary = "멈춘 가져오기를 이어서 한다")
    @ApiFailures("409")
    @PostMapping("/jobs/{jobId}/resume")
    public JiraJobResponse resume(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId) {
        return service.resume(userId(jwt), jobId);
    }

    @Operation(summary = "작업을 취소한다 — 이미 옮긴 것은 남고 저장한 토큰은 지운다")
    @ApiFailures("409")
    @PostMapping("/jobs/{jobId}/cancel")
    public JiraJobResponse cancel(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId) {
        return service.cancel(userId(jwt), jobId);
    }

    @Operation(summary = "이슈별 처리 결과를 조회한다")
    @GetMapping("/jobs/{jobId}/issues")
    public JiraIssuePage issues(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
                                @Parameter(description = "PENDING·RUNNING·DONE·PARTIAL·FAILED·SKIPPED. 비우면 전부")
                                @RequestParam(required = false) String status,
                                @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        return service.issues(userId(jwt), jobId, status, page, size);
    }

    @Operation(summary = "실패·건너뜀·경고 기록을 조회한다")
    @GetMapping("/jobs/{jobId}/log")
    public JiraLogPage log(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
                           @Parameter(description = "ERROR·WARN·INFO. 비우면 전부")
                           @RequestParam(required = false) String severity,
                           @RequestParam(defaultValue = "0") long afterId, @RequestParam(defaultValue = "100") int size) {
        return service.log(userId(jwt), jobId, severity, afterId, size);
    }

    @Operation(summary = "원본과 WorkTrack의 이슈·댓글·첨부 수를 대조한다")
    @GetMapping("/jobs/{jobId}/report")
    public JiraReportResponse report(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId) {
        return service.report(userId(jwt), jobId);
    }

    /** 이슈가 많으면 수십 MB가 된다 — 문자열로 모으지 않고 바로 흘린다. */
    @Operation(summary = "이슈별 결과와 기록을 CSV로 내려받는다")
    @GetMapping(value = "/jobs/{jobId}/report.csv")
    public void csv(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId, HttpServletResponse response)
            throws IOException {
        service.get(userId(jwt), jobId); // 권한·존재 오류는 본문을 쓰기 전에 JSON으로 낸다
        response.setContentType("text/csv;charset=UTF-8");
        response.setHeader("Content-Disposition", "attachment; filename=\"jira-import-" + jobId + ".csv\"");
        service.writeCsv(userId(jwt), jobId, response.getWriter());
    }
}
