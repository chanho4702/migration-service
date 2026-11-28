package com.platform.migrationservice.migration.confluence.archive.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.migration.confluence.archive.ArchiveException;
import com.platform.migrationservice.migration.confluence.archive.ArchiveLimits;
import com.platform.migrationservice.migration.confluence.archive.ConfluenceArchiveReader;
import com.platform.migrationservice.migration.confluence.archive.source.ArchiveSourceResolver;
import com.platform.migrationservice.migration.confluence.archive.source.RangeReader;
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
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 잡별 열린 컨플루언스 아카이브({@link ConfluenceArchiveReader}) — 노드마다 잡당 하나를 게으르게 연다.
 *
 * <h2>빌려 쓴다({@link Lease})</h2>
 * 발견 순회·EXTRACT 조립·첨부 스트림은 모두 {@link #lease}로 빌리고 다 쓰면 닫는다. 빌린 동안 그 리더는 닫히지 않는다 —
 * 유휴·상한 정리와 {@link #invalidate}는 <b>빌린 사람이 0인</b> 세션만 바로 닫고, 빌린 사람이 있으면 마지막 반납 때 닫는다
 * (리뷰 72 #8: 전송 중인 첨부 스트림의 채널을 다른 잡이 닫던 결함, {@code NotionExportSessions}와 같은 규칙).
 *
 * <h2>원본 지문</h2>
 * 마운트 zip은 크기 + 수정 시각 + 앞 64KB sha256, 풀린 디렉터리는 entities.xml의 같은 값, S3는 ETag(+크기).
 * 색인 작업 디렉터리는 지문마다 따로다(스테이징 {@code archive/{jobId}/{지문16}}) — 같은 경로에 다른 백업을 갈아 끼우면
 * 새 디렉터리에 새 색인을 만든다.
 *
 * <h2>델타가 열린 옛 세션을 쓰지 않게(리뷰 72 #5)</h2>
 * 세션을 열 때 그 잡의 실행 세대({@code max(migration_run.id)})를 적어 두고, {@link #lease}마다 다시 읽는다(V7
 * {@code idx_migration_run_job} 인덱스 조회 한 번). 델타 시작은 실행 행을 새로 넣으므로 세대가 오르면 그 노드의 캐시를
 * 버리고 다시 연다(지문을 다시 잰다) — DB만 보므로 <b>모든 노드</b>가 신호 없이 함께 무효화한다(노션 세션과 같은 방식).
 * 빌린 사람이 있는 옛 세션은 반납 때 닫힌다. {@link #invalidate}는 같은 일을 이 노드에서 즉시 하는 수동 경로다.
 */
@Component
@Slf4j
public class ConfluenceArchiveSessions {

    private static final int HEAD_BYTES = 64 * 1024;

    private final MigrationSourcePaths paths;
    private final StagingVolume staging;
    private final S3RangeReaderFactory s3;
    private final ObjectMapper objectMapper;
    private final ZoneId serverZone;
    private final int maxSessions;
    private final Duration idle;
    /** 실행 세대 조회(null이면 세대 검사 없음 — 단위 테스트). */
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final ArchiveLimits limits = ArchiveLimits.defaults();
    /** 접근 순서 — 정리 때 가장 오래 안 쓴 것부터 본다. */
    private final Map<Long, Entry> sessions = new LinkedHashMap<>(16, 0.75f, true);

    /** 세션 하나. refs·retired·lastUsed는 sessions 잠금 아래에서만 바꾼다. */
    private static final class Entry {
        final ConfluenceArchiveReader reader;
        final String fingerprint;
        final long generation;
        int refs;
        boolean retired;
        long lastUsed = System.nanoTime();

        Entry(ConfluenceArchiveReader reader, String fingerprint, long generation) {
            this.reader = reader;
            this.fingerprint = fingerprint;
            this.generation = generation;
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ConfluenceArchiveSessions(MigrationSourcePaths paths, StagingVolume staging, S3RangeReaderFactory s3,
                                     ObjectMapper objectMapper, org.springframework.jdbc.core.JdbcTemplate jdbc,
                                     @Value("${platform.migration.confluence-archive.server-time-zone:UTC}") String zone,
                                     @Value("${platform.migration.confluence-archive.sessions:4}") int maxSessions,
                                     @Value("${platform.migration.confluence-archive.session-idle:PT30M}") Duration idle) {
        this.paths = paths;
        this.staging = staging;
        this.s3 = s3;
        this.objectMapper = objectMapper;
        this.jdbc = jdbc;
        this.serverZone = ZoneId.of(zone == null || zone.isBlank() ? "UTC" : zone);
        this.maxSessions = Math.max(1, maxSessions);
        this.idle = idle;
    }

    /** DB 없이(실행 세대 검사 없음) — 단위 테스트용. */
    public ConfluenceArchiveSessions(MigrationSourcePaths paths, StagingVolume staging, S3RangeReaderFactory s3,
                                     ObjectMapper objectMapper,
                                     @Value("${platform.migration.confluence-archive.server-time-zone:UTC}") String zone,
                                     @Value("${platform.migration.confluence-archive.sessions:4}") int maxSessions,
                                     @Value("${platform.migration.confluence-archive.session-idle:PT30M}") Duration idle) {
        this.paths = paths;
        this.staging = staging;
        this.s3 = s3;
        this.objectMapper = objectMapper;
        this.jdbc = null;
        this.serverZone = ZoneId.of(zone == null || zone.isBlank() ? "UTC" : zone);
        this.maxSessions = Math.max(1, maxSessions);
        this.idle = idle;
    }

    /** 잡의 실행 세대 — 델타 시작이 실행 행을 넣으면 오른다. */
    private long generation(long jobId) {
        if (jdbc == null) {
            return 0;
        }
        Long g = jdbc.queryForObject("SELECT coalesce(max(id), 0) FROM migration_run WHERE job_id = ?", Long.class,
                jobId);
        return g == null ? 0 : g;
    }

    /** 빌린 리더. 다 쓰면 반드시 닫는다(try-with-resources). 두 번 닫아도 된다. */
    public final class Lease implements AutoCloseable {
        private final long jobId;
        private final Entry entry;
        private boolean released;

        private Lease(long jobId, Entry entry) {
            this.jobId = jobId;
            this.entry = entry;
        }

        public ConfluenceArchiveReader reader() {
            return entry.reader;
        }

        /** 이 세션을 연 때의 원본 지문. */
        public String fingerprint() {
            return entry.fingerprint;
        }

        @Override
        public void close() {
            boolean closeNow;
            synchronized (sessions) {
                if (released) {
                    return;
                }
                released = true;
                entry.refs--;
                entry.lastUsed = System.nanoTime();
                closeNow = entry.retired && entry.refs == 0;
            }
            if (closeNow) {
                closeQuietly(entry);
            }
        }

        long jobId() {
            return jobId;
        }
    }

    /**
     * 잡의 리더를 빌린다. 없으면 연다(첫 오픈은 색인 생성 — 큰 아카이브면 수 분). 실패는 단계 예외로 옮긴다.
     */
    public Lease lease(long jobId, MigrationSource source) {
        long generation = generation(jobId);
        Entry stale = null;
        synchronized (sessions) {
            evict();
            Entry existing = sessions.get(jobId);
            if (existing != null && existing.generation >= generation) {
                existing.refs++;
                existing.lastUsed = System.nanoTime();
                return new Lease(jobId, existing);
            }
            if (existing != null) {
                // 델타가 시작됐다(실행 세대 증가) — 옛 세션을 은퇴시키고 지문을 다시 재서 연다
                sessions.remove(jobId);
                existing.retired = true;
                if (existing.refs == 0) {
                    stale = existing;
                }
            }
        }
        closeQuietly(stale);
        Location location = locationOf(source);
        String fingerprint = fingerprint(location, source);
        ConfluenceArchiveReader opened = open(jobId, location, fingerprint, source);
        List<Entry> toClose = new ArrayList<>();
        Lease lease;
        synchronized (sessions) {
            Entry raced = sessions.get(jobId);
            if (raced != null) {
                raced.refs++;
                toClose.add(new Entry(opened, fingerprint, generation));
                lease = new Lease(jobId, raced);
            } else {
                Entry entry = new Entry(opened, fingerprint, generation);
                entry.refs = 1;
                sessions.put(jobId, entry);
                lease = new Lease(jobId, entry);
                toClose.addAll(trimToCapacity());
            }
        }
        toClose.forEach(ConfluenceArchiveSessions::closeQuietly);
        return lease;
    }

    /**
     * 이 잡의 세션을 버린다(델타 시작·원본 교체). 빌린 사람이 있으면 그들이 반납할 때 닫히고, 다음 {@link #lease}는 지문을 다시
     * 재서 연다(지문이 바뀌었으면 새 색인). BE4 델타 서비스가 부른다(리뷰 72 #5).
     */
    public void invalidate(long jobId) {
        Entry removed;
        synchronized (sessions) {
            removed = sessions.remove(jobId);
            if (removed == null) {
                return;
            }
            removed.retired = true;
            if (removed.refs > 0) {
                return; // 마지막 반납이 닫는다
            }
        }
        closeQuietly(removed);
    }

    /**
     * 원본의 지금 지문 — 마운트 zip: 크기·수정 시각·앞 64KB sha256 / 디렉터리: entities.xml의 같은 값 / S3: ETag·크기.
     * 델타가 "원본이 바뀌었나"를 판정하거나 기록할 때 쓴다. 원본을 읽지 못하면 단계 예외.
     */
    public String fingerprint(MigrationSource source) {
        return fingerprint(locationOf(source), source);
    }

    /** 지금 열려 있는 세션의 지문(없으면 null) — 테스트·진단용. */
    public String openFingerprint(long jobId) {
        synchronized (sessions) {
            Entry entry = sessions.get(jobId);
            return entry == null ? null : entry.fingerprint;
        }
    }

    public ZoneId serverZone() {
        return serverZone;
    }

    /** 모두 닫는다(종료·테스트). 빌린 사람이 있는 세션은 반납 때 닫힌다. */
    @PreDestroy
    public void closeAll() {
        List<Entry> now = new ArrayList<>();
        synchronized (sessions) {
            for (Entry entry : sessions.values()) {
                entry.retired = true;
                if (entry.refs == 0) {
                    now.add(entry);
                }
            }
            sessions.clear();
        }
        now.forEach(ConfluenceArchiveSessions::closeQuietly);
    }

    // ── 열기 ──

    private ConfluenceArchiveReader open(long jobId, Location location, String fingerprint, MigrationSource source) {
        String fp = shortHash(fingerprint);
        Path jobDir = staging.ensureDir(Path.of("archive", Long.toString(jobId)));
        removeOtherFingerprints(jobDir, fp);
        Path workDir = staging.ensureDir(Path.of("archive", Long.toString(jobId), fp));
        ArchiveSourceResolver resolver = new ArchiveSourceResolver(paths.root(), limits,
                s3.bind(source.getAuthToken()));
        try {
            String target = location.kind().equals("S3") ? location.value() : mountRelative(location.value());
            return ConfluenceArchiveReader.open(resolver, target, workDir, limits, objectMapper, serverZone);
        } catch (ArchiveException e) {
            throw e.toStageException();
        }
    }

    /** 지문이 바뀐 옛 색인 디렉터리는 지운다(같은 잡이 동시에 두 원본을 쓰지 않는다 — 세션은 잡당 하나). */
    private static void removeOtherFingerprints(Path jobDir, String keep) {
        try (Stream<Path> children = Files.list(jobDir)) {
            for (Path child : (Iterable<Path>) children::iterator) {
                if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) && !child.getFileName().toString().equals(keep)) {
                    deleteTree(child);
                }
            }
        } catch (IOException e) {
            log.warn("옛 아카이브 색인을 지우지 못했다 — 다음 열기에서 다시 시도한다: dir={}", jobDir.getFileName());
        }
    }

    private static void deleteTree(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> all = walk.sorted(java.util.Comparator.reverseOrder()).toList();
            for (Path p : all) {
                Files.deleteIfExists(p);
            }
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

    private String fingerprint(Location location, MigrationSource source) {
        if (location.kind().equals("S3")) {
            try (RangeReader reader = s3.open(location.value(), source.getAuthToken())) {
                long size = reader.length();
                return "s3:" + location.value() + ":" + size + ":" + reader.versionTag();
            } catch (IOException e) {
                throw new MigrationStageException(ConfluenceArchiveIssues.LOCATION_INVALID, true, e);
            }
        }
        Path path;
        try {
            path = paths.resolve(location.value());
        } catch (IllegalArgumentException e) {
            throw MigrationStageException.permanent(ConfluenceArchiveIssues.LOCATION_INVALID);
        }
        Path target = Files.isDirectory(path) ? path.resolve("entities.xml") : path;
        if (Files.isDirectory(path) && !Files.isRegularFile(target)) {
            // 폴더로 한 번 감싼 디렉터리 내보내기 — 지문은 디렉터리 자체의 수정 시각으로 대신한다
            target = path;
        }
        try {
            BasicFileAttributes attrs = Files.readAttributes(target, BasicFileAttributes.class);
            String head = attrs.isRegularFile() ? headHash(target) : "-";
            return "mount:" + location.value() + ":" + attrs.size() + ":" + attrs.lastModifiedTime().toMillis() + ":" + head;
        } catch (IOException e) {
            throw new MigrationStageException(ConfluenceArchiveIssues.LOCATION_INVALID, true, e);
        }
    }

    private static String headHash(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] head = in.readNBytes(HEAD_BYTES);
            return HexFormat.of().formatHex(sha256(head));
        }
    }

    private static String shortHash(String value) {
        return HexFormat.of().formatHex(sha256(value.getBytes(java.nio.charset.StandardCharsets.UTF_8))).substring(0, 16);
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    record Location(String kind, String value) {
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

    // ── 정리 ──

    /** 유휴(빌린 사람 0 + idle 초과) 세션을 닫는다. sessions 잠금 아래에서 부른다. */
    private void evict() {
        long now = System.nanoTime();
        List<Entry> closing = new ArrayList<>();
        sessions.entrySet().removeIf(e -> {
            Entry entry = e.getValue();
            if (entry.refs == 0 && now - entry.lastUsed > idle.toNanos()) {
                entry.retired = true;
                closing.add(entry);
                return true;
            }
            return false;
        });
        closing.forEach(ConfluenceArchiveSessions::closeQuietly);
    }

    /** 상한을 넘으면 빌린 사람이 없는 세션만 오래된 것부터 닫는다. 바쁜 세션뿐이면 상한을 잠시 넘긴다. */
    private List<Entry> trimToCapacity() {
        List<Entry> closing = new ArrayList<>();
        var it = sessions.entrySet().iterator();
        while (sessions.size() > maxSessions && it.hasNext()) {
            Entry entry = it.next().getValue();
            if (entry.refs == 0) {
                entry.retired = true;
                closing.add(entry);
                it.remove();
            }
        }
        if (sessions.size() > maxSessions) {
            log.info("아카이브 세션이 모두 사용 중이라 상한({})을 잠시 넘긴다: open={}", maxSessions, sessions.size());
        }
        return closing;
    }

    private static void closeQuietly(Entry entry) {
        if (entry == null) {
            return;
        }
        try {
            entry.reader.close();
        } catch (RuntimeException e) {
            log.warn("아카이브 세션을 닫지 못했다", e);
        }
    }

    /** 원장 집계용 — 열린 세션 수. */
    int openCount() {
        synchronized (sessions) {
            return sessions.size();
        }
    }

    /** 이 맵 복사본(테스트). */
    Map<Long, Integer> refsSnapshot() {
        synchronized (sessions) {
            Map<Long, Integer> out = new LinkedHashMap<>();
            sessions.forEach((k, v) -> out.put(k, v.refs));
            return out;
        }
    }
}
