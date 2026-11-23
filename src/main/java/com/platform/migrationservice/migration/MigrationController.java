package com.platform.migrationservice.migration;

import com.platform.migrationservice.migration.dto.ConfluenceDcProbeRequest;
import com.platform.migrationservice.migration.dto.ConfluenceDcProbeResponse;
import com.platform.migrationservice.migration.dto.MigrationDiscoverResponse;
import com.platform.migrationservice.migration.dto.MigrationItemEnqueueRequest;
import com.platform.migrationservice.migration.dto.MigrationItemPageResponse;
import com.platform.migrationservice.migration.dto.MigrationItemResponse;
import com.platform.migrationservice.migration.dto.MigrationJobCreateRequest;
import com.platform.migrationservice.migration.dto.MigrationJobDetailResponse;
import com.platform.migrationservice.migration.dto.MigrationJobSummary;
import com.platform.migrationservice.migration.dto.MigrationLinkFixupResponse;
import com.platform.migrationservice.migration.dto.MigrationArchiveListResponse;
import com.platform.migrationservice.migration.dto.MigrationBlobPageResponse;
import com.platform.migrationservice.migration.dto.MigrationIssuesResponse;
import com.platform.migrationservice.migration.dto.MigrationJobStatusResponse;
import com.platform.migrationservice.migration.dto.MigrationPreflightRequest;
import com.platform.migrationservice.migration.dto.MigrationPreflightResponse;
import com.platform.migrationservice.migration.dto.MigrationRunRequest;
import com.platform.migrationservice.migration.dto.MigrationCredentialsRequest;
import com.platform.migrationservice.migration.dto.MigrationItemSelection;
import com.platform.migrationservice.migration.dto.MigrationItemsAffected;
import com.platform.migrationservice.migration.dto.MigrationReconciliationResponse;
import org.springframework.web.bind.annotation.PutMapping;
import com.platform.migrationservice.migration.model.MigrationItemStatus;
import com.platform.migrationservice.migration.model.MigrationStage;
import com.platform.migrationservice.migration.report.MigrationJobResponse;
import com.platform.migrationservice.migration.report.MigrationReportResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import com.platform.migrationservice.config.ApiFailures;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;

import static com.platform.migrationservice.config.JwtPrincipal.userId;

@Tag(name = "Migrations", description = """
        컨플루언스(설치형 REST·XML 백업)·노션(API·내보내기) 원본을 위키로 옮기는 이관 작업의 생성·실행·보고.
        원본 점검·연결 확인·작업 목록은 전역 관리자만, 나머지는 대상 스페이스 ADMIN만 부를 수 있다.""")
@RestController
@RequestMapping("/api/migration")
@RequiredArgsConstructor
public class MigrationController {

    private final MigrationJobService migrations;
    private final MigrationJobStatusService statuses;
    private final MigrationSourceService sourcesService;
    private final MigrationRecoveryService recovery;
    private final MigrationBlobRetryService blobRetry;
    private final com.platform.migrationservice.migration.delta.MigrationDeltaService delta;

    @Operation(summary = "데드레터 항목을 다시 돌린다 — 끝난 작업이면 다시 연다")
    @ApiFailures("409")
    @PostMapping("/{jobId}/items/retry")
    public MigrationItemsAffected retryItems(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
                                             @Valid @RequestBody MigrationItemSelection req) {
        return recovery.retry(userId(jwt), jobId, req);
    }

    @Operation(summary = "데드레터 첨부를 다시 돌린다 — 그 문서를 원본부터 다시 처리한다(끝난 첨부는 건너뛴다)")
    @ApiFailures("409")
    @PostMapping("/{jobId}/blobs/retry")
    public org.springframework.http.ResponseEntity<com.platform.migrationservice.migration.dto.MigrationBlobRetryResponse>
            retryBlobs(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
                       @Valid @RequestBody com.platform.migrationservice.migration.dto.MigrationBlobRetryRequest req) {
        var result = blobRetry.retry(userId(jwt), jobId, req);
        return org.springframework.http.ResponseEntity.status(result.accepted() ? HttpStatus.ACCEPTED : HttpStatus.OK)
                .body(result);
    }

    @Operation(summary = "항목을 사유와 함께 건너뛴다(승인된 손실)")
    @PostMapping("/{jobId}/items/skip")
    public MigrationItemsAffected skipItems(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
                                            @Valid @RequestBody MigrationItemSelection req) {
        return recovery.skip(userId(jwt), jobId, req);
    }

    @Operation(summary = "끝난 작업의 원본 자격증명을 다시 넣는다 — 재시도·델타 전")
    @ApiFailures("409")
    @PutMapping("/{jobId}/source/credentials")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void replaceCredentials(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
                                   @Valid @RequestBody MigrationCredentialsRequest req) {
        recovery.replaceCredentials(userId(jwt), jobId, req.secret());
    }

    @Operation(summary = "끝난 작업의 원본·원장·위키 대조 리포트를 조회한다(없으면 계산을 시작한다)")
    @ApiFailures("409")
    @GetMapping("/{jobId}/reconciliation")
    public MigrationReconciliationResponse reconciliation(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
                                                          @Parameter(description = "true면 다시 계산한다")
                                                          @RequestParam(defaultValue = "false") boolean refresh) {
        return recovery.reconciliation(userId(jwt), jobId, refresh);
    }

    @Operation(summary = "대조 리포트를 CSV로 내려받는다")
    @ApiFailures("409")
    @GetMapping(value = "/{jobId}/reconciliation.csv", produces = "text/csv")
    public org.springframework.http.ResponseEntity<String> reconciliationCsv(@AuthenticationPrincipal Jwt jwt,
                                                                             @PathVariable long jobId) {
        return org.springframework.http.ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=\"migration-" + jobId + "-reconciliation.csv\"")
                .contentType(org.springframework.http.MediaType.parseMediaType("text/csv; charset=UTF-8"))
                .body(recovery.reconciliationCsv(userId(jwt), jobId));
    }

    /** 잡 만들기 전 점검 — 스테이징·위키 저장소·원본 접근·아카이브 판별. 차단 항목이 있으면 blocked. */
    @Operation(summary = "이관 원본·스테이징·위키 저장소를 잡 만들기 전에 점검한다")
    @PostMapping("/sources/preflight")
    public MigrationPreflightResponse preflight(@AuthenticationPrincipal Jwt jwt,
                                                @Valid @RequestBody MigrationPreflightRequest req) {
        return sourcesService.preflight(userId(jwt), req);
    }

    /** 서버 마운트 루트(MIGRATION_SOURCE_DIR) 아래 디렉터리·zip 목록. 루트 밖은 400. */
    @Operation(summary = "서버에 마운트된 원본 디렉터리의 하위 폴더와 zip 파일을 조회한다")
    @ApiFailures("400")
    @GetMapping("/sources/archives")
    public MigrationArchiveListResponse archives(@AuthenticationPrincipal Jwt jwt,
                                                 @Parameter(description = "루트 기준 상대경로. 비우면 루트")
                                                 @RequestParam(required = false) String path) {
        return sourcesService.listArchives(userId(jwt), path);
    }

    /** 연결 확인 — 토큰은 요청 본문으로만 들어오고 응답에는 실리지 않는다. */
    @Operation(summary = "컨플루언스 설치형 원본에 연결되는지 확인한다 — 토큰은 응답에 실리지 않는다")
    @PostMapping("/confluence-dc/probe")
    public ConfluenceDcProbeResponse probeConfluenceDc(@AuthenticationPrincipal Jwt jwt,
                                                       @Valid @RequestBody ConfluenceDcProbeRequest req) {
        return migrations.probeConfluenceDc(userId(jwt), req);
    }

    /** 관리자용 잡 목록(최신순). */
    @Operation(summary = "이관 작업 목록을 최신순으로 조회한다")
    @GetMapping
    public List<MigrationJobSummary> list(@AuthenticationPrincipal Jwt jwt) {
        return migrations.list(userId(jwt));
    }

    @Operation(summary = "이관 작업을 만든다")
    // 대상 스페이스는 본문의 targetSpaceId가 가리키고 그 실재는 위키에 묻는다 — 경로 변수가
    // 없어 공통 규칙이 404를 붙이지 못한다.
    @ApiFailures("404")
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public MigrationJobResponse create(@AuthenticationPrincipal Jwt jwt,
                                       @Valid @RequestBody MigrationJobCreateRequest req) {
        return migrations.create(userId(jwt), req);
    }

    @Operation(summary = "이관할 원본 문서를 대기열에 넣는다")
    @ApiFailures("409")
    @PostMapping("/{jobId}/items")
    @ResponseStatus(HttpStatus.CREATED)
    public MigrationItemResponse enqueue(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
                                         @Valid @RequestBody MigrationItemEnqueueRequest req) {
        return migrations.enqueue(userId(jwt), jobId, req);
    }

    /**
     * 원본 발견을 시작한다(비동기 202). 진행은 GET /{jobId}/status의 discovery로 본다. 다시 눌러도 안전하다 —
     * 도는 중이면 새로 시작하지 않고, 끝난 뒤면 처음부터 다시 훑되 이미 담긴 항목은 늘지 않는다.
     */
    @Operation(summary = "원본 발견을 시작한다 — 비동기이며 진행은 상태 조회로 본다")
    // 본문이 없어도 400이 난다 — 원본 정보가 잘못됐을 때다.
    @ApiFailures({"400", "409"})
    @PostMapping("/{jobId}/discover")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public MigrationDiscoverResponse discover(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId) {
        return migrations.discover(userId(jwt), jobId, Instant.now());
    }

    @Operation(summary = "이관 작업을 시작한다")
    // 본문이 없어도 400이 난다 — 발견을 건너뛴 채 시작하면 "옮길 항목이 없습니다"로 막힌다.
    @ApiFailures({"400", "409"})
    @PostMapping("/{jobId}/start")
    public MigrationJobResponse start(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId) {
        return migrations.start(userId(jwt), jobId, Instant.now());
    }

    /** 실행 시작. FULL = /start와 같다. DELTA는 W6. */
    @Operation(summary = "이관 실행을 시작한다(FULL 또는 DELTA)")
    @ApiFailures("409")
    @PostMapping("/{jobId}/runs")
    public MigrationJobResponse run(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
                                    @Valid @RequestBody MigrationRunRequest req) {
        if (req.type() == MigrationRunRequest.Type.DELTA) {
            delta.startDelta(userId(jwt), jobId, Instant.now(), false);
            return migrations.get(userId(jwt), jobId);
        }
        return migrations.run(userId(jwt), jobId, req.type().name(), Instant.now());
    }

    @Operation(summary = "이관 작업의 실행(FULL·DELTA) 이력을 조회한다")
    @GetMapping("/{jobId}/runs")
    public List<com.platform.migrationservice.migration.delta.MigrationDeltaService.Run> runs(
            @AuthenticationPrincipal Jwt jwt, @PathVariable long jobId) {
        return delta.runs(userId(jwt), jobId);
    }

    @Operation(summary = "원본에서 사라진 문서(삭제 후보)를 키셋으로 조회한다")
    @GetMapping("/{jobId}/delete-candidates")
    public com.platform.migrationservice.migration.delta.MigrationDeltaService.CandidatePage deleteCandidates(
            @AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
            @Parameter(description = "이 후보 id 다음부터(키셋)") @RequestParam(required = false) Long after,
            @Parameter(description = "최대 개수(1~500)") @RequestParam(defaultValue = "100") int limit) {
        return delta.candidates(userId(jwt), jobId, after, limit);
    }

    @Operation(summary = "삭제 후보를 승인해 위키 휴지통으로 보낸다(삭제 전파가 켜진 작업만)")
    @ApiFailures("409")
    @PostMapping("/{jobId}/delete-candidates/approve")
    public com.platform.migrationservice.migration.delta.MigrationDeltaService.Approval approveDeleteCandidates(
            @AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
            @Valid @RequestBody com.platform.migrationservice.migration.dto.MigrationDeleteApprovalRequest req) {
        return delta.approve(userId(jwt), jobId, req.ids(), Boolean.TRUE.equals(req.all()),
                Boolean.TRUE.equals(req.confirmLargeDelete()));
    }

    @Operation(summary = "실행 중인 이관 작업을 일시정지한다 — 진행 중이던 항목은 끝까지 간다")
    @ApiFailures("409")
    @PostMapping("/{jobId}/pause")
    public MigrationJobResponse pause(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId) {
        return migrations.pause(userId(jwt), jobId);
    }

    @Operation(summary = "일시정지한 이관 작업을 재개한다")
    @ApiFailures("409")
    @PostMapping("/{jobId}/resume")
    public MigrationJobResponse resume(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId) {
        return migrations.resume(userId(jwt), jobId);
    }

    /** 폴링 전용 — 집계·처리율·ETA·속도 제한·스테이징. 항목 수와 무관하게 가볍다. */
    @Operation(summary = "이관 작업의 진행 집계·처리율·남은 시간을 조회한다(폴링용)")
    @GetMapping("/{jobId}/status")
    public MigrationJobStatusResponse status(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId) {
        return statuses.status(userId(jwt), jobId);
    }

    @Operation(summary = "이관 이슈를 코드별로 집계하고 표본을 키셋으로 조회한다")
    @GetMapping("/{jobId}/issues")
    public MigrationIssuesResponse issues(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
                                          @Parameter(description = "이슈 코드 필터. 비우면 전체 표본")
                                          @RequestParam(required = false) String code,
                                          @Parameter(description = "이 id 다음부터(키셋)")
                                          @RequestParam(required = false) Long after,
                                          @Parameter(description = "최대 개수(1~500)")
                                          @RequestParam(defaultValue = "100") int limit) {
        return statuses.issues(userId(jwt), jobId, code, after, limit);
    }

    @Operation(summary = "이관 첨부 원장을 상태로 걸러 키셋으로 조회한다")
    @GetMapping("/{jobId}/blobs")
    public MigrationBlobPageResponse blobs(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
                                           @Parameter(description = "상태 필터. 비우면 전부")
                                           @RequestParam(required = false) MigrationItemStatus status,
                                           @Parameter(description = "이 id 다음부터(키셋)")
                                           @RequestParam(required = false) Long after,
                                           @Parameter(description = "최대 개수(1~500)")
                                           @RequestParam(defaultValue = "100") int limit) {
        return statuses.blobs(userId(jwt), jobId, status, after, limit);
    }

    @Operation(summary = "진행 중인 이관 작업을 취소한다")
    @ApiFailures("409")
    @PostMapping("/{jobId}/cancel")
    public MigrationJobResponse cancel(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId) {
        return migrations.cancel(userId(jwt), jobId, Instant.now());
    }

    @Operation(summary = "이관 작업의 진행 상황을 조회한다")
    @GetMapping("/{jobId}")
    public MigrationJobDetailResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId) {
        return migrations.detail(userId(jwt), jobId);
    }

    /** 항목 표. after가 있으면 키셋(nextAfter로 이어 부름), 없으면 page 번호(0부터, 호환). */
    @Operation(summary = "이관 항목을 상태·단계·오류 코드로 걸러 키셋(또는 페이지)으로 조회한다")
    @GetMapping("/{jobId}/items")
    public MigrationItemPageResponse items(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId,
                                           @Parameter(description = "항목 상태 필터. 비우면 전부")
                                           @RequestParam(required = false) MigrationItemStatus status,
                                           @Parameter(description = "이관 단계 필터. 비우면 전부")
                                           @RequestParam(required = false) MigrationStage stage,
                                           @Parameter(description = "마지막 오류 코드 필터")
                                           @RequestParam(required = false) String code,
                                           @Parameter(description = "이 id 다음부터(키셋). 주면 page는 무시")
                                           @RequestParam(required = false) Long after,
                                           @Parameter(description = "최대 개수(1~500, 기본 50)")
                                           @RequestParam(defaultValue = "50") int limit,
                                           @Parameter(description = "0부터 세는 페이지 번호(호환용)")
                                           @RequestParam(defaultValue = "0") int page) {
        return migrations.listItems(userId(jwt), jobId, status, stage, code, after, limit, page);
    }

    /**
     * 잡이 끝난 뒤 도는 링크 정리만 다시 돌린다. 옮긴 문서를 다시 이관하지 않는다 —
     * 이미 정리된 문서에는 임시 링크가 없어 손대지 않으므로 다시 눌러도 안전하다.
     */
    @Operation(summary = "끝난 작업의 링크 정리를 다시 돌린다 — 다시 눌러도 안전하다")
    @ApiFailures("409")
    @PostMapping("/{jobId}/link-fixup")
    public MigrationLinkFixupResponse rerunLinkFixup(@AuthenticationPrincipal Jwt jwt,
                                                     @PathVariable long jobId) {
        return migrations.rerunLinkFixup(userId(jwt), jobId);
    }

    @Operation(summary = "이관 결과 보고서를 조회한다")
    @GetMapping("/{jobId}/report")
    public MigrationReportResponse report(@AuthenticationPrincipal Jwt jwt, @PathVariable long jobId) {
        return migrations.report(userId(jwt), jobId);
    }
}
