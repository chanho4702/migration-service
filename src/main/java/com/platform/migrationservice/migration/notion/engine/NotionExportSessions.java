package com.platform.migrationservice.migration.notion.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.notion.export.ArchiveSource;
import com.platform.migrationservice.migration.notion.export.InMemoryNotionExportIndex;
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
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 잡별 노션 내보내기 세션 — 열린 파트들 + 가상 트리 색인. 노드마다 잡당 하나를 게으르게 만든다.
 *
 * <h2>왜 노드 메모리에 두는가</h2>
 * 색인은 아카이브 중앙 디렉터리에서 결정적으로 다시 만들 수 있다(파일이 그대로면 같은 결과). 그래서 원장에
 * 저장하지 않고, 처음 쓰는 노드가 {@link NotionExportScanner#scan}으로 만든다 — 2TB 내보내기라도 중앙
 * 디렉터리만 읽는다(수백 MB, 수 분). 힙은 해시 색인이라 페이지·첨부 10만 건당 약 13MB다. 수천만 엔트리가 되면
 * {@link NotionExportIndex} 포트를 DB·로컬 정렬 색인 구현으로 바꾼다(BE3 색인과 합칠 때 같이).
 *
 * <p>유휴 세션은 닫는다(기본 30분). 동시에 여는 잡 수도 상한이 있다(기본 4) — 넘으면 가장 오래 안 쓴 세션을
 * 닫는다. 닫힌 세션을 다시 쓰면 다시 만든다.</p>
 */
@Component
@Slf4j
public class NotionExportSessions {

    private static final Pattern PART_NUMBER = Pattern.compile("(\\d+)(?!.*\\d)");

    private final MigrationSourcePaths paths;
    private final ObjectMapper objectMapper;
    private final NotionExportScanner scanner = new NotionExportScanner();
    private final int maxSessions;
    private final Duration idle;
    private final NotionExportLimits limits = NotionExportLimits.defaults();
    private final Map<Long, Session> sessions = new LinkedHashMap<>(16, 0.75f, true);

    public NotionExportSessions(MigrationSourcePaths paths, ObjectMapper objectMapper,
                                @Value("${platform.migration.notion.export-sessions:4}") int maxSessions,
                                @Value("${platform.migration.notion.export-session-idle:PT30M}") Duration idle) {
        this.paths = paths;
        this.objectMapper = objectMapper;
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
        Session created = open(source);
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

    private Session open(MigrationSource source) {
        List<NotionExportPart> parts = parts(source);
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
            InMemoryNotionExportIndex index = new InMemoryNotionExportIndex();
            NotionExportScanSummary summary = scanner.scan(archive, index);
            log.info("노션 내보내기 색인: parts={} pages={} assets={} indexBytes={}",
                    summary.parts(), summary.pages(), summary.assets(), index.retainedBytes());
            return new Session(archive, index, summary, fingerprint(parts));
        } catch (NotionExportException exception) {
            closeQuietly(archive);
            throw NotionIssues.fromExport(exception);
        } catch (IOException exception) {
            closeQuietly(archive);
            throw new MigrationStageException(NotionIssues.EXPORT_IO, true, exception);
        }
    }

    /**
     * 원본 설정 → 파트 목록. 매니페스트({@code parts})가 있으면 그 순서, 없으면 {@code path}가 zip 하나거나
     * zip이 든 디렉터리(파일명 끝 번호 순 — 노션 {@code …-Part-N.zip}). 파트 순번은 공식 계약이 아니라
     * 매니페스트가 정본이다(기획 §C-4). S3는 아직 받지 않는다(Range 리더는 BE3 포트로 합칠 때).
     */
    List<NotionExportPart> parts(MigrationSource source) {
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
                    parts.add(new NotionExportPart(ordinal++, ArchiveSource.ofFile(paths.resolve(
                            paths.relativize(zip))), null, null));
                }
            } else {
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

    private static String fingerprint(List<NotionExportPart> parts) {
        StringBuilder out = new StringBuilder();
        for (NotionExportPart part : parts) {
            try {
                out.append(part.ordinal()).append(':').append(part.source().size()).append(';');
            } catch (IOException exception) {
                out.append(part.ordinal()).append(":?;");
            }
        }
        return out.toString();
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
