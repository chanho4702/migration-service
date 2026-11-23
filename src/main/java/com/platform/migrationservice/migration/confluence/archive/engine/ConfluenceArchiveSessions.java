package com.platform.migrationservice.migration.confluence.archive.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.migration.confluence.archive.ArchiveException;
import com.platform.migrationservice.migration.confluence.archive.ArchiveLimits;
import com.platform.migrationservice.migration.confluence.archive.ConfluenceArchiveReader;
import com.platform.migrationservice.migration.confluence.archive.source.ArchiveSourceResolver;
import com.platform.migrationservice.migration.confluence.archive.source.S3RangeReaderFactory;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.source.MigrationSourcePaths;
import com.platform.migrationservice.migration.staging.StagingVolume;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 잡별 열린 컨플루언스 아카이브({@link ConfluenceArchiveReader}) — 노드마다 잡당 하나를 게으르게 연다.
 *
 * 색인은 스테이징 볼륨 `archive/{jobId}/`에 남는다(지문이 같으면 다시 만들지 않는다). 그래서 세션을 닫아도
 * 다시 여는 비용은 zip 중앙 디렉터리 색인 열기 + entities 색인 열기(초 단위)다. 다중 노드는 각자 만들거나
 * 스테이징을 공유 볼륨에 둔다(E-1 X-7 결정).
 *
 * 유휴 세션은 닫는다(기본 30분, 마지막 사용 기준 — 발견은 배치마다 {@link #touch}한다). 동시에 여는 잡 수 상한
 * (기본 4)을 넘으면 <b>1분 넘게 안 쓴</b> 세션만 닫는다 — 쓰는 중인 세션을 닫으면 그 잡의 발견·첨부 스트림이 닫힌
 * 채널을 만나 서로 쫓아내기를 반복한다(리뷰 63 P1, 노션 세션과 같은 지적). 바쁜 세션뿐이면 상한을 잠시 넘긴다.
 */
@Component
@Slf4j
public class ConfluenceArchiveSessions {

    private final MigrationSourcePaths paths;
    private final StagingVolume staging;
    private final S3RangeReaderFactory s3;
    private final ObjectMapper objectMapper;
    private final ZoneId serverZone;
    private final int maxSessions;
    private final Duration idle;
    private static final Duration BUSY_WINDOW = Duration.ofMinutes(1);
    private final ArchiveLimits limits = ArchiveLimits.defaults();
    private final Map<Long, Entry> sessions = new LinkedHashMap<>(16, 0.75f, true);

    private record Entry(ConfluenceArchiveReader reader, String fingerprint, long[] lastUsed) {
    }

    public ConfluenceArchiveSessions(MigrationSourcePaths paths, StagingVolume staging, S3RangeReaderFactory s3,
                                     ObjectMapper objectMapper,
                                     @Value("${platform.migration.confluence-archive.server-time-zone:UTC}") String zone,
                                     @Value("${platform.migration.confluence-archive.sessions:4}") int maxSessions,
                                     @Value("${platform.migration.confluence-archive.session-idle:PT30M}") Duration idle) {
        this.paths = paths;
        this.staging = staging;
        this.s3 = s3;
        this.objectMapper = objectMapper;
        this.serverZone = ZoneId.of(zone == null || zone.isBlank() ? "UTC" : zone);
        this.maxSessions = Math.max(1, maxSessions);
        this.idle = idle;
    }

    /** 잡의 리더. 없으면 연다(첫 오픈은 색인 생성 — 큰 아카이브면 수 분). 실패는 단계 예외로 옮긴다. */
    public ConfluenceArchiveReader reader(long jobId, MigrationSource source) {
        String fingerprint = locationOf(source).fingerprint();
        synchronized (sessions) {
            evictIdle();
            Entry existing = sessions.get(jobId);
            if (existing != null && existing.fingerprint().equals(fingerprint)) {
                existing.lastUsed()[0] = System.nanoTime();
                return existing.reader();
            }
            if (existing != null) {
                closeQuietly(sessions.remove(jobId));
            }
        }
        ConfluenceArchiveReader opened = open(jobId, source);
        synchronized (sessions) {
            Entry raced = sessions.get(jobId);
            if (raced != null) {
                opened.close();
                return raced.reader();
            }
            long now = System.nanoTime();
            var it = sessions.entrySet().iterator();
            while (sessions.size() >= maxSessions && it.hasNext()) {
                var e = it.next(); // 접근 순서 — 가장 오래 안 쓴 것부터
                if (now - e.getValue().lastUsed()[0] > BUSY_WINDOW.toNanos()) {
                    closeQuietly(e.getValue());
                    it.remove();
                }
            }
            sessions.put(jobId, new Entry(opened, fingerprint, new long[]{System.nanoTime()}));
            return opened;
        }
    }

    /** 이 잡의 세션을 지금 쓰고 있다고 알린다(긴 순회가 유휴로 닫히지 않게). */
    public void touch(long jobId) {
        synchronized (sessions) {
            Entry entry = sessions.get(jobId);
            if (entry != null) {
                entry.lastUsed()[0] = System.nanoTime();
            }
        }
    }

    public ZoneId serverZone() {
        return serverZone;
    }

    public void close(long jobId) {
        synchronized (sessions) {
            closeQuietly(sessions.remove(jobId));
        }
    }

    @PreDestroy
    public void closeAll() {
        synchronized (sessions) {
            sessions.values().forEach(ConfluenceArchiveSessions::closeQuietly);
            sessions.clear();
        }
    }

    private ConfluenceArchiveReader open(long jobId, MigrationSource source) {
        Location location = locationOf(source);
        Path workDir = staging.ensureDir(Path.of("archive", Long.toString(jobId)));
        ArchiveSourceResolver resolver = new ArchiveSourceResolver(paths.root(), limits,
                s3.bind(source.getAuthToken()));
        try {
            String target = location.kind().equals("S3") ? location.value() : mountRelative(location.value());
            return ConfluenceArchiveReader.open(resolver, target, workDir, limits, objectMapper, serverZone);
        } catch (ArchiveException e) {
            throw e.toStageException();
        }
    }

    /** MigrationSourcePaths로 루트 안을 다시 확인한 뒤(심볼릭 링크 재검사) 리졸버용 상대 경로로. */
    private String mountRelative(String relative) {
        try {
            return paths.relativize(paths.resolve(relative));
        } catch (IllegalArgumentException e) {
            throw MigrationStageException.permanent(ConfluenceArchiveIssues.LOCATION_INVALID);
        }
    }

    record Location(String kind, String value) {
        String fingerprint() {
            return kind + ":" + value;
        }
    }

    Location locationOf(MigrationSource source) {
        if (source == null || source.getConfigJson() == null) {
            throw MigrationStageException.permanent(ConfluenceArchiveIssues.LOCATION_INVALID);
        }
        JsonNode loc;
        try {
            loc = objectMapper.readTree(source.getConfigJson()).path("location");
        } catch (IOException e) {
            throw MigrationStageException.permanent(ConfluenceArchiveIssues.LOCATION_INVALID);
        }
        String kind = loc.path("kind").asText("MOUNT");
        List<String> parts = new ArrayList<>();
        for (JsonNode part : loc.path("parts")) {
            String v = part.path("S3".equals(kind) ? "uri" : "path").asText("");
            if (!v.isBlank()) {
                parts.add(v);
            }
        }
        if (parts.size() > 1) {
            throw MigrationStageException.permanent(ConfluenceArchiveIssues.MULTIPART_UNSUPPORTED);
        }
        String value = "S3".equals(kind) ? loc.path("uri").asText("") : loc.path("path").asText("");
        if (value.isBlank() && parts.size() == 1) {
            value = parts.get(0);
        }
        if (value.isBlank()) {
            throw MigrationStageException.permanent(ConfluenceArchiveIssues.LOCATION_INVALID);
        }
        return new Location("S3".equals(kind) ? "S3" : "MOUNT", value);
    }

    private void evictIdle() {
        long now = System.nanoTime();
        sessions.entrySet().removeIf(e -> {
            if (now - e.getValue().lastUsed()[0] > idle.toNanos()) {
                closeQuietly(e.getValue());
                return true;
            }
            return false;
        });
    }

    private static void closeQuietly(Entry entry) {
        if (entry == null) {
            return;
        }
        try {
            entry.reader().close();
        } catch (RuntimeException e) {
            log.warn("아카이브 세션을 닫지 못했다", e);
        }
    }
}
