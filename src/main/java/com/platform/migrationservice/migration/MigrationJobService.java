package com.platform.migrationservice.migration;

import com.platform.common.error.ConflictException;
import com.platform.common.error.ForbiddenException;
import com.platform.common.error.NotFoundException;
import com.platform.common.error.ServiceUnavailableException;
import com.platform.migrationservice.migration.confluence.dc.ConfluenceDcClient;
import com.platform.migrationservice.migration.confluence.dc.ConfluenceDcCodes;
import com.platform.migrationservice.migration.confluence.dc.ConfluenceDcCredentials;
import com.platform.migrationservice.migration.confluence.dc.ConfluenceSpaceProbe;
import com.platform.migrationservice.migration.confluence.link.MigrationLinkFixupService;
import com.platform.migrationservice.migration.dto.ConfluenceDcProbeRequest;
import com.platform.migrationservice.migration.dto.ConfluenceDcProbeResponse;
import com.platform.migrationservice.migration.dto.MigrationDiscoverResponse;
import com.platform.migrationservice.migration.dto.MigrationItemEnqueueRequest;
import com.platform.migrationservice.migration.dto.MigrationItemPageResponse;
import com.platform.migrationservice.migration.dto.MigrationItemResponse;
import com.platform.migrationservice.migration.dto.MigrationJobCounts;
import com.platform.migrationservice.migration.dto.MigrationJobCreateRequest;
import com.platform.migrationservice.migration.dto.MigrationJobDetailResponse;
import com.platform.migrationservice.migration.dto.MigrationJobIssueResponse;
import com.platform.migrationservice.migration.dto.MigrationLinkFixupResponse;
import com.platform.migrationservice.migration.dto.MigrationJobSummary;
import com.platform.migrationservice.migration.dto.MigrationSourceSummary;
import com.platform.migrationservice.migration.model.MigrationItem;
import com.platform.migrationservice.migration.model.MigrationItemStatus;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.model.MigrationStage;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.migration.report.MigrationDeadLetterResponse;
import com.platform.migrationservice.migration.report.MigrationIssueSummary;
import com.platform.migrationservice.migration.report.MigrationJobResponse;
import com.platform.migrationservice.migration.report.MigrationReportResponse;
import com.platform.migrationservice.migration.report.MigrationStageCount;
import com.platform.migrationservice.migration.report.MigrationStatusCount;
import com.platform.migrationservice.migration.repository.MigrationIssueRepository;
import com.platform.migrationservice.migration.repository.MigrationItemRepository;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.permission.PermissionClient;
import com.platform.migrationservice.permission.SpaceAction;
import com.platform.migrationservice.wiki.WikiImportApi;
import com.platform.migrationservice.wiki.WikiImportCodes;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.discovery.MigrationDiscoveryRunner;
import com.platform.migrationservice.migration.dto.MigrationJobOptionsRequest;
import com.platform.migrationservice.migration.dto.MigrationLocationRequest;
import com.platform.migrationservice.migration.dto.MigrationSpaceMappingRequest;
import com.platform.migrationservice.migration.ledger.MigrationCounters;
import com.platform.migrationservice.migration.model.MigrationDiscoveryState;
import com.platform.migrationservice.migration.model.MigrationJobOptions;
import com.platform.migrationservice.migration.model.MigrationSpaceMapping;
import com.platform.migrationservice.migration.ratelimit.SourceRateLimiter;
import com.platform.migrationservice.migration.repository.MigrationSpaceMappingRepository;
import com.platform.migrationservice.migration.secret.MigrationSecretCipher;
import com.platform.migrationservice.migration.source.MigrationSourcePaths;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * migration job의 수명주기와 보고서. 대상 스페이스 ADMIN만 job을 만들고 읽을 수 있다 —
 * 보고서에는 아직 옮기지 않은 외부 객체 ID가 들어가므로 VIEW 권한으로는 열지 않는다.
 */
@Service
@RequiredArgsConstructor
@Transactional
public class MigrationJobService {

    /** 발견을 건너뛰고 시작을 눌렀을 때의 안내. 프론트는 이 문장을 그대로 보여준다. */
    public static final String MIGRATION_NOTHING_DISCOVERED =
            "옮길 항목이 없습니다 — 먼저 원본 발견을 실행하세요";

    /** 관리 화면 목록 상한 — 최신 것부터 이만큼만 본다. */
    public static final int JOB_LIST_SIZE = 50;

    /** 실패 항목 표의 한 페이지 크기. */
    public static final int ITEM_PAGE_SIZE = 50;

    /** 보고서에 싣는 데드레터 상한. 전량은 항목 API로 본다. */
    public static final int REPORT_DEAD_LETTER_LIMIT = 500;

    private final MigrationJobRepository jobs;
    private final MigrationItemRepository items;
    private final MigrationIssueRepository issues;
    private final MigrationSourceRepository sources;
    private final MigrationItemIntake intake;
    private final WikiImportApi wiki;
    private final PermissionClient permissions;
    private final ConfluenceDcClient dcClient;
    private final MigrationDiscoveryRunner discovery;
    private final MigrationLinkFixupService linkFixup;
    private final MigrationCounters counters;
    private final MigrationSecretCipher secrets;
    private final MigrationSpaceMappingRepository spaceMappings;
    private final MigrationSourcePaths sourcePaths;
    private final SourceRateLimiter rateLimiter;
    private final ObjectMapper json;
    private final com.platform.migrationservice.migration.worker.MigrationFinalizer finalizer;
    private final org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    /**
     * 원본에 붙을 수 있는지 확인한다. 여기서만 stage 코드를 HTTP 상태로 바꾼다 — worker 밖에서
     * 부르는 유일한 DC 호출이고, 관리자는 "왜 안 되는지"를 화면에서 바로 봐야 한다.
     */
    @Transactional(readOnly = true)
    public ConfluenceDcProbeResponse probeConfluenceDc(long userId, ConfluenceDcProbeRequest req) {
        requireGlobalAdmin(userId);
        ConfluenceDcCredentials credentials =
                new ConfluenceDcCredentials(req.baseUrl(), req.spaceKey(), req.token());
        try {
            ConfluenceSpaceProbe probe = dcClient.probe(credentials);
            if (probe.spaceName() == null || probe.spaceName().isBlank()) {
                throw new NotFoundException("원본 스페이스를 찾을 수 없습니다: " + req.spaceKey());
            }
            return new ConfluenceDcProbeResponse(probe.spaceName(), probe.homepageId(), probe.pageCount());
        } catch (MigrationStageException e) {
            throw toApiFailure(e, req.spaceKey());
        }
    }

    public MigrationJobResponse create(long userId, MigrationJobCreateRequest req) {
        if (req.targetSpaceId() != null) {
            requireTargetSpace(userId, req.targetSpaceId());
            requireAdmin(userId, req.targetSpaceId());
        } else if (req.spaceMappings() == null || req.spaceMappings().isEmpty()) {
            throw new IllegalArgumentException("대상 스페이스(targetSpaceId)나 스페이스 매핑(spaceMappings)을 지정하세요");
        }
        SourceSpec spec = sourceSpec(req);
        if (spec.secret() != null && !secrets.isConfigured()) {
            // 평문 폴백이 없다(C-8) — 키 없이 토큰을 받아 두면 DB와 백업에 평문이 남는다.
            throw new ServiceUnavailableException(
                    "이관 비밀 키(MIGRATION_SECRET_KEY)가 설정되지 않아 원본 자격증명을 저장할 수 없습니다 — 운영자에게 문의하세요");
        }
        List<MigrationSpaceMappingRequest> mappings = req.spaceMappings() == null ? List.of() : req.spaceMappings();
        boolean needsGlobal = false;
        for (MigrationSpaceMappingRequest mapping : mappings) {
            if (mapping.targetSpaceId() != null) {
                requireTargetSpace(userId, mapping.targetSpaceId());
                requireAdmin(userId, mapping.targetSpaceId());
            } else if (mapping.createSpace() != null) {
                needsGlobal = true;
            } else {
                throw new IllegalArgumentException("스페이스 매핑에 대상이 없습니다: " + mapping.sourceSpaceKey());
            }
        }
        if (needsGlobal) {
            requireGlobalAdmin(userId);
        }
        MigrationJob job = MigrationJob.create(req.provider(), spec.instanceId(), req.targetSpaceId(), userId,
                req.mode());
        job.applyOptions(options(req).toJson());
        job = jobs.save(job);
        if (spec.dc() != null) {
            sources.save(MigrationSource.of(job.getId(), spec.dc().baseUrl(), spec.dc().spaceKey(), spec.dc().token()));
            if (req.options() != null && req.options().sourceRateLimit() != null) {
                rateLimiter.setBudget(ConfluenceDcClient.sourceRef(spec.dc()), req.options().sourceRateLimit());
            }
        } else if (spec.configJson() != null || spec.secret() != null) {
            sources.save(MigrationSource.ofConfig(job.getId(), spec.configJson(), spec.secret()));
        }
        for (MigrationSpaceMappingRequest mapping : mappings) {
            spaceMappings.save(MigrationSpaceMapping.of(job.getId(), mapping.sourceSpaceKey(), mapping.targetSpaceId(),
                    mapping.createSpace() == null ? null : mapping.createSpace().key(),
                    mapping.createSpace() == null ? null : mapping.createSpace().name()));
        }
        return MigrationJobResponse.from(job, 0);
    }

    private record SourceSpec(String instanceId, ConfluenceDcCredentials dc, String configJson, String secret) {
    }

    /** 공급자별 원본 입력을 검증하고 저장할 모양(설정 JSON + 비밀)으로 나눈다. */
    private SourceSpec sourceSpec(MigrationJobCreateRequest req) {
        String explicit = req.sourceInstanceId() == null || req.sourceInstanceId().isBlank()
                ? null : req.sourceInstanceId().trim();
        switch (req.provider()) {
            case CONFLUENCE_DC -> {
                if (req.source() == null) {
                    throw new IllegalArgumentException("원본 컨플루언스 접속 정보가 필요합니다");
                }
                ConfluenceDcCredentials credentials = new ConfluenceDcCredentials(req.source().baseUrl(),
                        req.source().spaceKey(), req.source().token());
                // 원본 주소의 호스트가 곧 인스턴스 식별자다 — 관리자에게 같은 값을 두 번 묻지 않는다.
                return new SourceSpec(explicit == null ? credentials.instanceId() : explicit, credentials,
                        null, credentials.token());
            }
            case CONFLUENCE_ARCHIVE, NOTION_EXPORT -> {
                MigrationLocationRequest location = req.location();
                if (location == null) {
                    throw new IllegalArgumentException("원본 아카이브 위치(서버 경로 또는 S3 URI)가 필요합니다");
                }
                if (explicit == null) {
                    throw new IllegalArgumentException(
                            "원본 인스턴스 식별자가 필요합니다 — 원본 사이트 주소의 호스트(예: wiki.example.com)를 넣으세요");
                }
                if (req.provider() == MigrationProvider.NOTION_EXPORT
                        && (location.kind() == MigrationLocationRequest.Kind.S3
                        || MigrationSourceService.hasS3Part(location))) {
                    throw new IllegalArgumentException(MigrationSourceService.NOTION_S3_UNSUPPORTED);
                }
                ObjectNode config = json.createObjectNode();
                ObjectNode loc = config.putObject("location");
                loc.put("kind", location.kind().name());
                if (location.kind() == MigrationLocationRequest.Kind.MOUNT) {
                    if (location.path() == null || location.path().isBlank()) {
                        throw new IllegalArgumentException("서버 경로를 선택하세요");
                    }
                    loc.put("path", sourcePaths.relativize(sourcePaths.resolve(location.path())));
                } else {
                    if (location.uri() == null || !location.uri().startsWith("s3://")
                            || location.uri().length() <= "s3://".length()) {
                        throw new IllegalArgumentException("S3 위치는 s3://버킷/키 형식이어야 합니다");
                    }
                    loc.put("uri", location.uri());
                }
                if (location.parts() != null && !location.parts().isEmpty()) {
                    var parts = loc.putArray("parts");
                    for (MigrationLocationRequest.Part part : location.parts()) {
                        ObjectNode node = parts.addObject();
                        if (part.path() != null) {
                            node.put("path", sourcePaths.relativize(sourcePaths.resolve(part.path())));
                        }
                        if (part.uri() != null) {
                            node.put("uri", part.uri());
                        }
                        if (part.sizeBytes() != null) {
                            node.put("sizeBytes", part.sizeBytes());
                        }
                        if (part.sha256() != null) {
                            node.put("sha256", part.sha256());
                        }
                    }
                }
                String secret = null;
                if (location.credentials() != null) {
                    try {
                        secret = json.writeValueAsString(location.credentials());
                    } catch (Exception e) {
                        throw new IllegalArgumentException("S3 자격증명 형식이 올바르지 않습니다");
                    }
                }
                return new SourceSpec(explicit, null, config.toString(), secret);
            }
            case NOTION -> {
                if (explicit == null) {
                    throw new IllegalArgumentException("원본 인스턴스 식별자(노션 워크스페이스 id)가 필요합니다");
                }
                if (req.notion() == null) {
                    // 토큰 없는 노션 잡 — 항목을 관리 API로 직접 넣는 예전 방식(발견기 없이). W8이 토큰 경로를 쓴다.
                    return new SourceSpec(explicit, null, null, null);
                }
                ObjectNode config = json.createObjectNode();
                var roots = config.putArray("rootPageIds");
                if (req.notion().rootPageIds() != null) {
                    req.notion().rootPageIds().forEach(roots::add);
                }
                return new SourceSpec(explicit, null, config.toString(), req.notion().token());
            }
            default -> throw new IllegalArgumentException("지원하지 않는 원본입니다: " + req.provider());
        }
    }

    private static MigrationJobOptions options(MigrationJobCreateRequest req) {
        MigrationJobOptions defaults = MigrationJobOptions.defaults();
        MigrationJobOptionsRequest o = req.options();
        if (o == null) {
            return defaults;
        }
        if (o.sourceRateLimit() != null && req.provider() == MigrationProvider.NOTION && o.sourceRateLimit() > 3) {
            throw new IllegalArgumentException("노션 API 원본 예산은 초당 3회를 넘길 수 없습니다");
        }
        return new MigrationJobOptions(
                o.historyVersions() == null ? defaults.historyVersions() : o.historyVersions(),
                o.attachmentVersions() == null ? defaults.attachmentVersions() : o.attachmentVersions().name(),
                o.deferIndexing() == null ? defaults.deferIndexing() : o.deferIndexing(),
                o.propagateDeletes() == null ? defaults.propagateDeletes() : o.propagateDeletes().name(),
                o.forgetCredentials() == null ? defaults.forgetCredentials() : o.forgetCredentials(),
                o.sourceRateLimit());
    }

    /**
     * 원본 발견을 시작한다(비동기, 감사 S-24). 이미 도는 중이면 새로 시작하지 않는다(멱등). 응답의 세 수는
     * 지금까지 원장에 담긴 수이고, 진행은 상태 API로 본다. 게이트웨이 10초 타임아웃에 걸리지 않는다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public MigrationDiscoverResponse discover(long userId, long jobId, Instant now) {
        MigrationJob job = requireJob(userId, jobId);
        if (job.getStatus() != MigrationJobStatus.PENDING) {
            throw new ConflictException("이미 시작된 job에는 원본을 추가할 수 없습니다: " + job.getStatus());
        }
        if (job.getProvider() == MigrationProvider.CONFLUENCE_DC && !sources.existsById(jobId)) {
            throw new ConflictException("이 작업에는 원본 정보가 없습니다");
        }
        MigrationDiscoveryState state = discovery.request(jobId, now);
        int total = (int) Math.min(Integer.MAX_VALUE, counters.read(jobId).total("PAGE"));
        return new MigrationDiscoverResponse(total, 0, 0, state.name());
    }

    /** 관리자 목록 — 최신순. 원본 토큰은 실리지 않는다. */
    @Transactional(readOnly = true)
    public List<MigrationJobSummary> list(long userId) {
        requireGlobalAdmin(userId);
        List<MigrationJob> latest = jobs.findAllByOrderByIdDesc(Limit.of(JOB_LIST_SIZE));
        // 원본은 한 번에 읽는다(N+1 제거, S-20).
        Map<Long, MigrationSource> byJob = new java.util.HashMap<>();
        sources.findAllById(latest.stream().map(MigrationJob::getId).toList())
                .forEach(source -> byJob.put(source.getJobId(), source));
        return latest.stream().map(job -> MigrationJobSummary.from(job, byJob.get(job.getId()))).toList();
    }

    /**
     * 항목 표. {@code after}가 있으면 키셋(다음 묶음은 nextAfter로), 없으면 예전 page 번호 방식이다 —
     * page 방식도 총계는 집계에서 읽고(count(*) 없음), 페이지 안은 id 키셋으로 건너뛴다.
     */
    /** page 번호 방식이 건너뛸 수 있는 최대 행 수. */
    static final int MAX_PAGE_OFFSET = 10_000;

    @Transactional(readOnly = true)
    public MigrationItemPageResponse listItems(long userId, long jobId, MigrationItemStatus status,
                                               MigrationStage stage, int page) {
        return listItems(userId, jobId, status, stage, null, null, ITEM_PAGE_SIZE, page);
    }

    @Transactional(readOnly = true)
    public MigrationItemPageResponse listItems(long userId, long jobId, MigrationItemStatus status,
                                               MigrationStage stage, String code, Long after, int limit, int page) {
        requireJob(userId, jobId);
        int size = Math.max(1, Math.min(limit, 500));
        MigrationCounters.Snapshot snapshot = counters.read(jobId);
        long total = code != null ? -1 : snapshot.rows().stream()
                .filter(r -> r.kind().equals("PAGE"))
                .filter(r -> status == null || r.status() == status)
                .filter(r -> stage == null || r.stage().equals(stage.name()))
                .mapToLong(MigrationCounters.Row::n).sum();
        List<MigrationItem> found;
        int pageNumber;
        if (after != null) {
            found = items.findKeyset(jobId, after, status, stage, code, org.springframework.data.domain.Limit.of(size));
            pageNumber = -1;
        } else {
            pageNumber = Math.max(page, 0);
            // 깊은 OFFSET은 앞 행을 전부 읽는다(Codex 64 #12) — page 방식은 앞쪽만, 그 너머는 키셋(after)으로
            if ((long) pageNumber * size > MAX_PAGE_OFFSET) {
                throw new IllegalArgumentException("앞 " + MAX_PAGE_OFFSET + "건 너머는 page 대신 after(nextAfter)로 넘기세요");
            }
            found = items.findPage(jobId, status, stage, code, pageNumber * size, size);
        }
        Long nextAfter = found.size() == size ? found.get(found.size() - 1).getId() : null;
        return new MigrationItemPageResponse(found.stream().map(MigrationItemResponse::from).toList(),
                pageNumber, size, total, nextAfter);
    }

    @Transactional(readOnly = true)
    public MigrationJobDetailResponse detail(long userId, long jobId) {
        MigrationJob job = requireJob(userId, jobId);
        MigrationCounters.Snapshot snapshot = counters.read(jobId);
        return MigrationJobDetailResponse.of(
                MigrationJobResponse.from(job, snapshot.total("PAGE")),
                sources.findById(jobId).map(MigrationSourceSummary::from).orElse(null),
                new MigrationJobCounts(statusCounts(snapshot), stageCounts(snapshot)),
                issues.findByJobIdAndItemIdIsNullOrderByIdAsc(jobId).stream()
                        .map(MigrationJobIssueResponse::from)
                        .toList())
                .withOptions(MigrationJobOptions.parse(job.getOptionsJson()));
    }

    /**
     * 링크 정리를 다시 돌린다. 잡이 끝난 뒤 도는 pass라 위키가 잠깐 죽으면 통째로 실패할 수
     * 있는데, 그때 옮긴 문서 수백 건을 다시 이관할 수는 없다 — 정리만 따로 다시 돌린다.
     *
     * 끝난 잡에만 연다. 진행 중에 돌리면 아직 안 만들어진 문서를 가리키는 임시 링크가 "끝내 못
     * 찾음"으로 확정되어 원본 URL로 되돌아간다.
     *
     * 트랜잭션을 열지 않는 이유는 discover와 같다 — 문서마다 위키를 왕복하는 동안 잡 행을 잡고
     * 있으면 안 되고, 문서 하나의 실패가 나머지 정리를 무르면 안 된다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public MigrationLinkFixupResponse rerunLinkFixup(long userId, long jobId) {
        MigrationJob job = requireJob(userId, jobId);
        if (!job.getStatus().isTerminal() || job.getStatus() == MigrationJobStatus.CANCELLED) {
            throw new ConflictException("끝난 작업에만 링크 정리를 다시 돌릴 수 있습니다: " + job.getStatus());
        }
        MigrationLinkFixupService.Result result;
        try {
            result = linkFixup.rerun(jobId);
        } catch (MigrationStageException e) {
            // 위키 일시 장애·속도 제한 — 커서는 확정된 문서 뒤에 남아 있으니 다시 누르면 그 자리부터(64 #3).
            throw new ServiceUnavailableException("위키에 연결할 수 없어 링크 정리를 멈췄습니다 — 잠시 뒤 다시 시도하세요");
        }
        return new MigrationLinkFixupResponse(jobId, result.touched(), result.failed());
    }

    /**
     * 원본 객체를 job에 등록한다. 같은 외부 객체를 다시 넣어도 새 item을 만들지 않는다 —
     * extractor가 중단 후 재개해도 job이 부풀지 않아야 한다.
     *
     * 트랜잭션을 열지 않는 이유: 두 재시도가 동시에 들어오면 둘 다 조회에서 못 찾고 같은
     * `(job_id, source_key)`를 넣으려 한다. 하나는 unique 제약에 걸리는데, 그 예외가 열린
     * 트랜잭션을 rollback-only로 만들면 같은 트랜잭션에서 다시 읽어 멱등 응답을 줄 수 없다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public MigrationItemResponse enqueue(long userId, long jobId, MigrationItemEnqueueRequest req) {
        MigrationJob job = requireJob(userId, jobId);
        if (job.getStatus() != MigrationJobStatus.PENDING) {
            throw new ConflictException("이미 시작된 job에는 원본을 추가할 수 없습니다: " + job.getStatus());
        }
        String sourceKey = MigrationItem.sourceKeyFor(req.externalObjectId());
        Optional<MigrationItem> existing = items.findByJobIdAndSourceKey(jobId, sourceKey);
        if (existing.isPresent()) {
            return MigrationItemResponse.from(existing.get());
        }
        try {
            return MigrationItemResponse.from(intake.insert(jobId, req));
        } catch (DataIntegrityViolationException e) {
            return items.findByJobIdAndSourceKey(jobId, sourceKey)
                    .map(MigrationItemResponse::from)
                    .orElseThrow(() -> e);
        }
    }

    /** 등록을 마감하고 worker가 집을 수 있게 한다. 이후 enqueue는 409다. */
    public MigrationJobResponse start(long userId, long jobId, Instant now) {
        MigrationJob job = lockJob(userId, jobId);
        if (job.getStatus() != MigrationJobStatus.PENDING) {
            throw new ConflictException("이미 시작된 job입니다: " + job.getStatus());
        }
        if (job.getDiscoveryState() == MigrationDiscoveryState.RUNNING) {
            throw new ConflictException("원본 발견이 아직 진행 중입니다 — 끝난 뒤 시작하세요");
        }
        if (job.getDiscoveryState() == MigrationDiscoveryState.FAILED) {
            // 일부만 발견한 채 시작하면 나머지 문서가 빠진 잡이 COMPLETED로 끝난다(60 P1). 수동 등록(IDLE)은 그대로.
            throw new ConflictException("원본 발견이 중간에 실패했습니다 — 발견을 다시 실행해 끝까지 마친 뒤 시작하세요");
        }
        long itemCount = counters.read(jobId).total("PAGE");
        if (itemCount == 0) {
            // 항목 0으로 시작하면 job이 즉시 COMPLETED로 마감돼 "성공적으로 아무것도 안 옮겼다"가 된다.
            throw new IllegalArgumentException(MIGRATION_NOTHING_DISCOVERED);
        }
        createMappedSpaces(job);
        bindDefaultTarget(job);
        job.start(now);
        // FULL 실행 기록(W6 실행 모델). 델타는 MigrationDeltaService가 연다.
        jdbcTemplate.update("INSERT INTO migration_run (job_id, type, status, started_at) VALUES (?, 'FULL', 'RUNNING', ?)",
                jobId, java.sql.Timestamp.from(now));
        return MigrationJobResponse.from(job, itemCount);
    }

    public MigrationJobResponse cancel(long userId, long jobId, Instant now) {
        MigrationJob job = lockJob(userId, jobId);
        if (job.getStatus() != MigrationJobStatus.PENDING && job.getStatus() != MigrationJobStatus.RUNNING
                && job.getStatus() != MigrationJobStatus.PAUSED) {
            throw new ConflictException("이미 종료된 job입니다: " + job.getStatus());
        }
        finalizer.abandon(jobId); // 마무리 중이었어도 단계를 접는다(상태 CHECK: 단계는 RUNNING에서만)
        job.cancel(now);
        forgetCredentialsIfRequested(job, now);
        jobs.saveAndFlush(job); // 아래 JDBC 갱신을 엔티티 flush가 되돌리지 않게 먼저 내보낸다
        // 취소와 같은 트랜잭션에서 보조 상태도 닫는다(72 #12) — 열린 실행은 CANCELLED로, 도는 발견은 종료 + lease·토큰 해제.
        // 발견 상태에 CANCELLED 값은 없으므로(스키마 변경 없이) FAILED + 오류 JOB_CANCELLED로 닫는다.
        jdbcTemplate.update("UPDATE migration_run SET status = 'CANCELLED', completed_at = ? WHERE job_id = ? AND completed_at IS NULL",
                java.sql.Timestamp.from(now), jobId);
        jdbcTemplate.update("""
                UPDATE migration_job SET discovery_state = 'FAILED', discovery_error = 'JOB_CANCELLED',
                       discovery_owner = NULL, discovery_token = NULL, discovery_lease_expires_at = NULL,
                       discovery_finished_at = ?
                 WHERE id = ? AND discovery_state = 'RUNNING'
                """, java.sql.Timestamp.from(now), jobId);
        return MigrationJobResponse.from(job, counters.read(jobId).total("PAGE"));
    }

    /**
     * "새로 만들기" 스페이스 매핑을 위키에 만든다(E-2.8, 키 멱등 — 같은 키가 있으면 그 스페이스를 쓴다).
     * 시작 전에 해 두어야 공급자 handler가 대상 id를 바로 쓴다.
     */
    private void createMappedSpaces(MigrationJob job) {
        for (MigrationSpaceMapping mapping : spaceMappings.findByKeyJobIdOrderByKeySourceSpaceKeyAsc(job.getId())) {
            if (mapping.getTargetSpaceId() != null || mapping.getCreateSpaceKey() == null) {
                continue;
            }
            try {
                WikiImportApi.SpaceCreated created = wiki.createSpace(job.getRequestedBy(),
                        mapping.getCreateSpaceKey(), mapping.getCreateSpaceName() == null
                                ? mapping.getCreateSpaceKey() : mapping.getCreateSpaceName());
                mapping.bindCreatedSpace(created.spaceId());
                spaceMappings.save(mapping);
            } catch (MigrationStageException e) {
                if (WikiImportCodes.UNAVAILABLE.equals(e.getCode())) {
                    throw new ServiceUnavailableException("위키에 연결할 수 없습니다");
                }
                throw new IllegalArgumentException("대상 스페이스를 만들 수 없습니다: " + mapping.getCreateSpaceKey());
            }
        }
    }

    /**
     * 대상 없이 만든 잡(새 스페이스만 만드는 잡) — 매핑이 하나이거나 기본("*") 매핑이 있으면 그 스페이스를 잡의 기본 대상으로
     * 둔다. 공급자 handler·대조·재색인은 잡 대상을 기본으로 쓰므로 이것으로 충분하다. 여러 원본 스페이스를 각자 다른 곳으로
     * 보내는 잡(아카이브·노션)은 handler가 매핑을 원본 스페이스별로 푼다.
     */
    private void bindDefaultTarget(MigrationJob job) {
        if (job.getTargetSpaceId() != null) {
            return;
        }
        List<MigrationSpaceMapping> all = spaceMappings.findByKeyJobIdOrderByKeySourceSpaceKeyAsc(job.getId());
        MigrationSpaceMapping chosen = all.stream().filter(m -> "*".equals(m.getKey().getSourceSpaceKey()))
                .findFirst().orElse(all.size() == 1 ? all.get(0) : null);
        if (chosen != null && chosen.getTargetSpaceId() != null) {
            job.bindTargetSpace(chosen.getTargetSpaceId());
        }
    }

    /** 일시정지(전환일 운영). 진행 중이던 항목은 끝까지 가고 새로 집지 않는다. */
    public MigrationJobResponse pause(long userId, long jobId) {
        MigrationJob job = lockJob(userId, jobId);
        if (job.getStatus() != MigrationJobStatus.RUNNING) {
            throw new ConflictException("실행 중인 작업만 일시정지할 수 있습니다: " + job.getStatus());
        }
        finalizer.abandon(jobId); // 재개하면 소진 판정부터 다시(링크 정리 커서는 남는다)
        job.pause();
        return MigrationJobResponse.from(job, counters.read(jobId).total("PAGE"));
    }

    public MigrationJobResponse resume(long userId, long jobId) {
        MigrationJob job = lockJob(userId, jobId);
        if (job.getStatus() != MigrationJobStatus.PAUSED) {
            throw new ConflictException("일시정지된 작업만 재개할 수 있습니다: " + job.getStatus());
        }
        job.resume();
        return MigrationJobResponse.from(job, counters.read(jobId).total("PAGE"));
    }

    /**
     * 실행 시작(E-1 {@code POST /{id}/runs}). FULL은 {@link #start}와 같다. DELTA는 W6에서 붙는다.
     */
    public MigrationJobResponse run(long userId, long jobId, String type, Instant now) {
        if (type == null || type.equalsIgnoreCase("FULL")) {
            return start(userId, jobId, now);
        }
        if (type.equalsIgnoreCase("DELTA")) {
            throw new IllegalStateException("DELTA는 MigrationDeltaService가 연다");
        }
        throw new IllegalArgumentException("실행 종류는 FULL 또는 DELTA입니다");
    }

    /** 잡이 끝났거나 취소되면 원본 자격증명을 파기한다(옵션 forgetCredentials, 기본 true, C-8). */
    public void forgetCredentialsIfRequested(MigrationJob job, Instant now) {
        if (!MigrationJobOptions.parse(job.getOptionsJson()).forgetCredentials()) {
            return;
        }
        sources.findById(job.getId()).ifPresent(source -> {
            if (source.forgetCredentials(now)) {
                sources.save(source);
            }
        });
    }

    @Transactional(readOnly = true)
    public MigrationJobResponse get(long userId, long jobId) {
        MigrationJob job = requireJob(userId, jobId);
        return MigrationJobResponse.from(job, counters.read(jobId).total("PAGE"));
    }

    @Transactional(readOnly = true)
    public MigrationReportResponse report(long userId, long jobId) {
        MigrationJob job = requireJob(userId, jobId);
        MigrationCounters.Snapshot snapshot = counters.read(jobId);
        Map<String, Long> byStatus = statusCounts(snapshot);
        Map<String, Long> byStage = stageCounts(snapshot);
        // severity는 문자열 컬럼이라 DB 정렬이 심각도 순이 아니다. 심각한 것부터 보이게 여기서 정렬한다.
        List<MigrationIssueSummary> summaries = issues.summarize(jobId).stream()
                .sorted(Comparator.comparing((MigrationIssueSummary s) -> s.severity().ordinal()).reversed()
                        .thenComparing(MigrationIssueSummary::code))
                .toList();
        // 데드레터는 앞쪽 REPORT_DEAD_LETTER_LIMIT건만 싣는다(S-13) — 전량은 항목 키셋 API(status=DEAD_LETTER)로.
        List<MigrationDeadLetterResponse> deadLetters = items
                .findKeyset(jobId, 0L, MigrationItemStatus.DEAD_LETTER, null, null,
                        org.springframework.data.domain.Limit.of(REPORT_DEAD_LETTER_LIMIT)).stream()
                .map(MigrationDeadLetterResponse::from)
                .toList();
        return new MigrationReportResponse(MigrationJobResponse.from(job, snapshot.total("PAGE")),
                byStatus, byStage, summaries, deadLetters);
    }

    /** 다른 서비스(상태·이슈 조회)가 같은 권한 규칙을 쓴다 — 대상 스페이스 ADMIN. */
    public MigrationJob requireJobAccess(long userId, long jobId) {
        return requireJob(userId, jobId);
    }

    /** 전역 관리자 확인(원본 점검·마운트 목록). */
    public void requireGlobalAdminAccess(long userId) {
        requireGlobalAdmin(userId);
    }

    private MigrationJob requireJob(long userId, long jobId) {
        MigrationJob job = jobs.findById(jobId)
                .orElseThrow(() -> new NotFoundException("마이그레이션 작업을 찾을 수 없습니다: " + jobId));
        requireJobAdmin(userId, job);
        return job;
    }

    /** 대상 스페이스 ADMIN. 대상 없이 만든 잡(스페이스 매핑만)은 만들 때처럼 전역 관리자. */
    private void requireJobAdmin(long userId, MigrationJob job) {
        if (job.getTargetSpaceId() == null) {
            requireGlobalAdmin(userId);
        } else {
            requireAdmin(userId, job.getTargetSpaceId());
        }
    }

    /**
     * 상태를 바꾸기 전에 행을 잠근다. 동시 `start`/`cancel`이 같은 상태를 읽고 둘 다 통과하면
     * 뒤늦은 쪽이 커밋 시점의 낙관적 락 실패로 500을 내는데, 사용자에게는 상태 충돌(409)이어야 한다.
     */
    private MigrationJob lockJob(long userId, long jobId) {
        MigrationJob job = jobs.findByIdForUpdate(jobId)
                .orElseThrow(() -> new NotFoundException("마이그레이션 작업을 찾을 수 없습니다: " + jobId));
        requireJobAdmin(userId, job);
        return job;
    }

    /**
     * 대상 스페이스가 위키에 있는가. 우리 DB에는 스페이스가 없으므로 위키에 묻는다.
     *
     * 권한 판정보다 먼저 하는 이유: 없는 스페이스에 403을 주면 "권한이 없다"로 읽혀 관리자가
     * 엉뚱한 곳을 본다. 위키가 닿지 않으면 "없다"가 아니라 **503**이다 — 여기서 404로 뭉개면
     * 위키가 잠깐 죽은 사이에 만든 잡이 스페이스를 잘못 짚은 것처럼 보인다.
     */
    private void requireTargetSpace(long userId, Long spaceId) {
        if (spaceId == null) {
            throw new NotFoundException("스페이스를 찾을 수 없습니다: " + spaceId);
        }
        try {
            if (wiki.getSpace(userId, spaceId).isEmpty()) {
                throw new NotFoundException("스페이스를 찾을 수 없습니다: " + spaceId);
            }
        } catch (MigrationStageException e) {
            if (WikiImportCodes.UNAVAILABLE.equals(e.getCode())) {
                throw new ServiceUnavailableException("위키에 연결할 수 없습니다");
            }
            if (WikiImportCodes.NOT_FOUND.equals(e.getCode())) {
                throw new NotFoundException("스페이스를 찾을 수 없습니다: " + spaceId);
            }
            throw new ServiceUnavailableException("위키가 요청을 거부했습니다");
        }
    }

    private void requireAdmin(long userId, Long spaceId) {
        if (spaceId == null || !permissions.isAllowed(userId, spaceId, SpaceAction.ADMIN)) {
            throw new ForbiddenException("마이그레이션 권한이 없습니다");
        }
    }

    /**
     * 전역 관리자 판정 — 전역 grant의 유무가 아니라 org의 ADMIN 판정을 본다(전역 열람자도 grant는 있다). 연결 확인과 잡
     * 목록은 대상 스페이스가 아직 없거나 여러 스페이스에 걸치므로 스페이스 ADMIN으로는 판정할 수 없다.
     */
    private void requireGlobalAdmin(long userId) {
        if (!permissions.isGlobalAdmin(userId)) {
            throw new ForbiddenException("마이그레이션 관리는 전역 관리자만 할 수 있습니다");
        }
    }

    private static Map<String, Long> statusCounts(MigrationCounters.Snapshot snapshot) {
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (MigrationCounters.Row row : snapshot.of("PAGE")) {
            byStatus.merge(row.status().name(), row.n(), Long::sum);
        }
        byStatus.values().removeIf(v -> v == 0);
        return byStatus;
    }

    private static Map<String, Long> stageCounts(MigrationCounters.Snapshot snapshot) {
        Map<String, Long> byStage = new LinkedHashMap<>();
        for (MigrationCounters.Row row : snapshot.of("PAGE")) {
            byStage.merge(row.stage(), row.n(), Long::sum);
        }
        byStage.values().removeIf(v -> v == 0);
        return byStage;
    }

    /**
     * stage 코드를 사용자에게 보일 오류로 옮긴다. 가용성 장애만 503이고 나머지는 요청 문제다 —
     * gRPC 권한 판정에서 쓰는 것과 같은 원칙(코드로 분기, 뭉뚱그리지 않는다).
     */
    private RuntimeException toApiFailure(MigrationStageException e, String spaceKey) {
        return switch (e.getCode()) {
            case ConfluenceDcCodes.AUTH ->
                    new ForbiddenException("원본 컨플루언스 인증에 실패했습니다 — 토큰과 권한을 확인하세요");
            case ConfluenceDcCodes.NOT_FOUND -> new NotFoundException(
                    spaceKey == null ? "원본에서 대상을 찾을 수 없습니다"
                            : "원본 스페이스를 찾을 수 없습니다: " + spaceKey);
            case ConfluenceDcCodes.UNAVAILABLE ->
                    new ServiceUnavailableException("원본 컨플루언스에 연결할 수 없습니다");
            case ConfluenceDcCodes.THROTTLED ->
                    new ServiceUnavailableException("원본 컨플루언스가 요청 속도를 제한하고 있습니다 — 잠시 뒤 다시 시도하세요");
            case ConfluenceDcCodes.REDIRECT_REFUSED ->
                    new IllegalArgumentException("원본 주소가 다른 곳으로 넘깁니다 — 최종 주소를 직접 입력하세요");
            default -> new IllegalArgumentException("원본 컨플루언스 응답을 이해할 수 없습니다");
        };
    }
}
