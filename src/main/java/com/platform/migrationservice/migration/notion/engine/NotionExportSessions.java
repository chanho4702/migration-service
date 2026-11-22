package com.platform.migrationservice.migration.notion.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.notion.export.ArchiveSource;
import com.platform.migrationservice.migration.notion.export.NotionArchive;
import com.platform.migrationservice.migration.notion.export.NotionExportArchive;
import com.platform.migrationservice.migration.notion.export.NotionExportException;
import com.platform.migrationservice.migration.notion.export.NotionExportIndex;
import com.platform.migrationservice.migration.notion.export.NotionExportLimits;
import com.platform.migrationservice.migration.notion.export.NotionExportPart;
import com.platform.migrationservice.migration.notion.export.NotionExportScanSummary;
import com.platform.migrationservice.migration.notion.export.NotionExportScanner;
import com.platform.migrationservice.migration.source.MigrationSourcePaths;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.migration.worker.MigrationWorkerProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 잡별 노션 내보내기 세션 — 열린 파트 파일 핸들 + 원장 색인 리더. 노드마다 잡당 하나를 게으르게 연다.
 *
 * <h2>색인은 원장에 있다(2TB 기준 AC-1)</h2>
 * 엔트리 색인(경로 → 파트·오프셋·크기·CRC)은 {@code migration_archive_entry}(job 파티션)에 둔다 — 노드 힙은
 * 엔트리 수와 무관하다(세션이 들고 있는 것은 파일 핸들과 작은 LRU뿐). 색인은 <b>첫 노드 한 곳만</b> 만든다:
 * {@link ArchiveIndexStore#claim}이 상태 행을 잠가 BUILD를 한 노드에만 주고, 다른 노드는 BUSY를 받아
 * THROTTLED({@code NOTION_EXPORT_INDEX_BUILDING})로 잠깐 물러났다가 READY가 되면 그대로 쓴다. 재시작도 READY를
 * 보고 다시 만들지 않는다. 원본 파일(경로·크기·수정 시각 지문)이 바뀌었을 때만 다시 만든다.
 *
 * <p>빌드는 중앙 디렉터리를 흘려 읽으며 1,000건씩 배치로 넣고, 배치마다 빌드 lease를 연장한다(죽으면 lease가
 * 끝나 다른 노드가 이어받아 처음부터 다시 만든다 — 색인은 결정적이다).</p>
 *
 * <p>유휴 세션은 닫는다(기본 30분). 동시에 여는 잡 수도 상한이 있다(기본 4).</p>
 */
@Component
@Slf4j
public class NotionExportSessions {

    private static final Pattern PART_NUMBER = Pattern.compile("(\\d+)(?!.*\\d)");

    static final String FORMAT = "NOTION_EXPORT";
    static final String INDEX_BUILDING = "NOTION_EXPORT_INDEX_BUILDING";
    static final String INDEX_LEASE_LOST = "NOTION_EXPORT_INDEX_LEASE_LOST";
    private static final Duration BUSY_RETRY = Duration.ofSeconds(15);

    private final MigrationSourcePaths paths;
    private final ObjectMapper objectMapper;
    private final ArchiveIndexStore store;
    private final JdbcTemplate jdbc;
    private final Supplier<String> owner;
    private final Duration lease;
    private final NotionExportScanner scanner = new NotionExportScanner();
    private final int maxSessions;
    private final Duration idle;
    private final NotionExportLimits limits = NotionExportLimits.defaults();
    private final Map<Long, Session> sessions = new LinkedHashMap<>(16, 0.75f, true);

    @Autowired
    public NotionExportSessions(MigrationSourcePaths paths, ObjectMapper objectMapper, ArchiveIndexStore store,
                                JdbcTemplate jdbc, MigrationWorkerProperties worker,
                                @Value("${platform.migration.notion.export-sessions:4}") int maxSessions,
                                @Value("${platform.migration.notion.export-session-idle:PT30M}") Duration idle) {
        this(paths, objectMapper, store, jdbc, worker::workerId, worker.lease(), maxSessions, idle);
    }

    /** 노드 id·lease를 직접 주는 생성자(두 노드 동시 시작 테스트). */
    public NotionExportSessions(MigrationSourcePaths paths, ObjectMapper objectMapper, ArchiveIndexStore store,
                                JdbcTemplate jdbc, Supplier<String> owner, Duration lease, int maxSessions,
                                Duration idle) {
        this.paths = paths;
        this.objectMapper = objectMapper;
        this.store = store;
        this.jdbc = jdbc;
        this.owner = owner;
        this.lease = lease;
        this.maxSessions = Math.max(1, maxSessions);
        this.idle = idle;
    }

    /** 열린 아카이브 + 색인 + 발견 요약. */
    public record Session(NotionArchive archive, NotionExportIndex index, NotionExportScanSummary summary,
                          String fingerprint) {
    }

    /**
     * 잡의 세션. 없으면 열고 훑는다. 아카이브 거부(포맷·폭탄·경로)는 비재시도, IO는 재시도 실패로 올린다.
     */
    public Session session(long jobId, MigrationSource source) {
        synchronized (sessions) {
            evictIdle();
            Session existing = sessions.get(jobId);
            if (existing != null) {
                touch(jobId);
                return existing;
            }
        }
        Session created = open(jobId, source);
        synchronized (sessions) {
            Session raced = sessions.get(jobId);
            if (raced != null) {
                closeQuietly(created);
                return raced;
            }
            while (sessions.size() >= maxSessions) {
                Long eldest = sessions.keySet().iterator().next();
                closeQuietly(sessions.remove(eldest));
                lastUsed.remove(eldest);
            }
            sessions.put(jobId, created);
            touch(jobId);
            return created;
        }
    }

    public NotionExportScanner scanner() {
        return scanner;
    }

    /** 잡이 끝났거나 원본이 바뀌었을 때. */
    public void close(long jobId) {
        synchronized (sessions) {
            closeQuietly(sessions.remove(jobId));
            lastUsed.remove(jobId);
        }
    }

    @PreDestroy
    public void closeAll() {
        synchronized (sessions) {
            sessions.values().forEach(NotionExportSessions::closeQuietly);
            sessions.clear();
            lastUsed.clear();
        }
    }

    private final Map<Long, Long> lastUsed = new LinkedHashMap<>();

    private void touch(long jobId) {
        lastUsed.put(jobId, System.nanoTime());
    }

    private void evictIdle() {
        long now = System.nanoTime();
        List<Long> stale = new ArrayList<>();
        lastUsed.forEach((jobId, at) -> {
            if (now - at > idle.toNanos()) {
                stale.add(jobId);
            }
        });
        for (Long jobId : stale) {
            closeQuietly(sessions.remove(jobId));
            lastUsed.remove(jobId);
        }
    }

    private Session open(long jobId, MigrationSource source) {
        List<Path> files = new ArrayList<>();
        List<NotionExportPart> parts = parts(source, files);
        String fingerprint = fingerprint(files);
        NotionArchive archive;
        try {
            archive = NotionExportArchive.open(parts, limits);
        } catch (NotionExportException exception) {
            closeParts(parts);
            throw NotionIssues.fromExport(exception);
        } catch (IOException exception) {
            closeParts(parts);
            throw new MigrationStageException(NotionIssues.EXPORT_IO, true, exception);
        }
        try {
            return ready(jobId, archive, fingerprint);
        } catch (RuntimeException exception) {
            closeQuietly(archive);
            throw exception;
        }
    }

    /** 색인이 READY인 세션. 없으면(이 노드가 BUILD를 받으면) 만든다. 다른 노드가 만드는 중이면 물러난다. */
    private Session ready(long jobId, NotionArchive archive, String fingerprint) {
        String me = owner.get();
        ArchiveIndexStore.ClaimResult claim = store.claim(jobId, FORMAT, fingerprint, me, lease, Instant.now());
        switch (claim.claim()) {
            case READY -> {
                return new Session(archive, JdbcNotionExportIndex.reader(jdbc, jobId, claim.state().pages(),
                        claim.state().assets()), summary(claim.state().summaryJson()), fingerprint);
            }
            case BUSY -> throw MigrationStageException.throttled(INDEX_BUILDING, BUSY_RETRY);
            case FAILED -> throw MigrationStageException.permanent(claim.state().errorCode());
            default -> {
                return build(jobId, archive, fingerprint, me);
            }
        }
    }

    private Session build(long jobId, NotionArchive archive, String fingerprint, String me) {
        JdbcNotionExportIndex writer = JdbcNotionExportIndex.writer(jdbc, jobId, () -> {
            if (!store.renew(jobId, me, lease)) {
                throw new MigrationStageException(INDEX_LEASE_LOST, true);
            }
        });
        NotionExportScanSummary summary;
        try {
            summary = scanner.scan(archive, writer);
        } catch (NotionExportException exception) {
            MigrationStageException failure = NotionIssues.fromExport(exception);
            store.fail(jobId, me, failure.getCode());
            throw failure;
        } catch (IOException exception) {
            store.fail(jobId, me, NotionIssues.EXPORT_IO);
            throw new MigrationStageException(NotionIssues.EXPORT_IO, true, exception);
        } catch (MigrationStageException exception) {
            if (!INDEX_LEASE_LOST.equals(exception.getCode())) {
                store.fail(jobId, me, exception.getCode());
            }
            throw exception;
        }
        String summaryJson;
        try {
            summaryJson = objectMapper.writeValueAsString(summary);
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
        if (!store.finish(jobId, me, summary.entries(), summary.pages(), summary.assets(), summary.declaredBytes(),
                summaryJson)) {
            throw new MigrationStageException(INDEX_LEASE_LOST, true);
        }
        log.info("노션 내보내기 색인(원장): job={} parts={} entries={} pages={} assets={}",
                jobId, summary.parts(), summary.entries(), summary.pages(), summary.assets());
        return new Session(archive, JdbcNotionExportIndex.reader(jdbc, jobId, summary.pages(), summary.assets()),
                summary, fingerprint);
    }

    private NotionExportScanSummary summary(String json) {
        if (json == null) {
            throw MigrationStageException.retryable(INDEX_BUILDING);
        }
        try {
            return objectMapper.readValue(json, NotionExportScanSummary.class);
        } catch (IOException exception) {
            throw new MigrationStageException(NotionIssues.SOURCE_INVALID, false, exception);
        }
    }

    /**
     * 원본 설정 → 파트 목록. 매니페스트({@code parts})가 있으면 그 순서, 없으면 {@code path}가 zip 하나거나
     * zip이 든 디렉터리(파일명 끝 번호 순 — 노션 {@code …-Part-N.zip}). 파트 순번은 공식 계약이 아니라
     * 매니페스트가 정본이다(기획 §C-4). S3는 아직 받지 않는다(Range 리더는 BE3 포트로 합칠 때).
     */
    List<NotionExportPart> parts(MigrationSource source, List<Path> files) {
        JsonNode location;
        try {
            location = source == null || source.getConfigJson() == null ? null
                    : objectMapper.readTree(source.getConfigJson()).path("location");
        } catch (IOException exception) {
            throw MigrationStageException.permanent(NotionIssues.SOURCE_INVALID);
        }
        if (location == null || location.isMissingNode()) {
            throw MigrationStageException.permanent(NotionIssues.SOURCE_MISSING);
        }
        if ("S3".equals(location.path("kind").asText())) {
            throw MigrationStageException.permanent(NotionIssues.EXPORT_S3_UNSUPPORTED);
        }
        List<NotionExportPart> parts = new ArrayList<>();
        try {
            JsonNode manifest = location.path("parts");
            if (manifest.isArray() && !manifest.isEmpty()) {
                int ordinal = 1;
                for (JsonNode part : manifest) {
                    if (!part.hasNonNull("path")) {
                        closeParts(parts);
                        throw MigrationStageException.permanent(NotionIssues.EXPORT_S3_UNSUPPORTED);
                    }
                    Path file = paths.resolve(part.path("path").asText());
                    files.add(file);
                    parts.add(new NotionExportPart(ordinal++, ArchiveSource.ofFile(file),
                            part.hasNonNull("sizeBytes") ? part.path("sizeBytes").asLong() : null,
                            part.hasNonNull("sha256") ? part.path("sha256").asText() : null));
                }
                return parts;
            }
            Path base = paths.resolve(location.path("path").asText(""));
            if (Files.isDirectory(base)) {
                List<Path> zips;
                try (Stream<Path> listed = Files.list(base)) {
                    zips = listed.filter(path -> path.getFileName().toString().toLowerCase().endsWith(".zip"))
                            .sorted(Comparator.comparingLong(NotionExportSessions::partNumber)
                                    .thenComparing(path -> path.getFileName().toString()))
                            .toList();
                }
                int ordinal = 1;
                for (Path zip : zips) {
                    Path file = paths.resolve(paths.relativize(zip));
                    files.add(file);
                    parts.add(new NotionExportPart(ordinal++, ArchiveSource.ofFile(file), null, null));
                }
            } else {
                files.add(base);
                parts.add(new NotionExportPart(1, ArchiveSource.ofFile(base), null, null));
            }
        } catch (IllegalArgumentException exception) {
            closeParts(parts);
            throw new MigrationStageException(NotionIssues.SOURCE_INVALID, false, exception);
        } catch (IOException exception) {
            closeParts(parts);
            throw new MigrationStageException(NotionIssues.EXPORT_IO, true, exception);
        }
        if (parts.isEmpty()) {
            throw MigrationStageException.permanent(NotionIssues.SOURCE_MISSING);
        }
        return parts;
    }

    private static long partNumber(Path path) {
        Matcher matcher = PART_NUMBER.matcher(path.getFileName().toString());
        return matcher.find() ? Long.parseLong(matcher.group(1).length() > 18 ? "0" : matcher.group(1)) : 0;
    }

    /** 파트 목록 지문 — 순서·경로·크기·수정 시각. 같은 파일이면 같은 값이라 색인을 다시 만들지 않는다. */
    private String fingerprint(List<Path> files) {
        StringBuilder out = new StringBuilder();
        int ordinal = 1;
        for (Path file : files) {
            out.append(ordinal++).append('|').append(paths.relativize(file)).append('|');
            try {
                out.append(Files.size(file)).append('|').append(Files.getLastModifiedTime(file).toMillis());
            } catch (IOException exception) {
                out.append('?');
            }
            out.append(';');
        }
        return NotionExportDiscoverySource.sha256(out.toString());
    }

    private static void closeParts(List<NotionExportPart> parts) {
        for (NotionExportPart part : parts) {
            try {
                part.source().close();
            } catch (IOException ignored) {
                // 닫기 실패는 원인 예외를 가리지 않게 버린다
            }
        }
    }

    private static void closeQuietly(Session session) {
        if (session != null) {
            closeQuietly(session.archive());
        }
    }

    private static void closeQuietly(NotionArchive archive) {
        try {
            archive.close();
        } catch (IOException ignored) {
            // 세션 정리 — 이미 닫힌 채널 등
        }
    }
}
