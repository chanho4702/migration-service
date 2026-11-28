package com.platform.migrationservice.migration;

import com.platform.migrationservice.migration.confluence.dc.ConfluenceDcClient;
import com.platform.migrationservice.migration.confluence.dc.ConfluenceDcCredentials;
import com.platform.migrationservice.migration.dto.MigrationArchiveEntry;
import com.platform.migrationservice.migration.dto.MigrationArchiveListResponse;
import com.platform.migrationservice.migration.dto.MigrationLocationRequest;
import com.platform.migrationservice.migration.dto.MigrationPreflightRequest;
import com.platform.migrationservice.migration.dto.MigrationPreflightResponse;
import com.platform.migrationservice.migration.dto.MigrationPreflightResponse.Check;
import com.platform.migrationservice.migration.dto.MigrationPreflightResponse.Level;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.secret.MigrationSecretCipher;
import com.platform.migrationservice.migration.source.MigrationSourceDetector;
import com.platform.migrationservice.migration.source.MigrationSourcePaths;
import com.platform.migrationservice.migration.source.SourceFingerprint;
import com.platform.migrationservice.migration.staging.StagingVolume;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import com.platform.migrationservice.wiki.WikiImportApi;
import com.platform.migrationservice.wiki.WikiUploadClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * 잡 만들기 전 점검(W0 프리플라이트)과 마운트 루트 탐색(E-1). 전역 관리자만 부른다.
 */
@Service
@RequiredArgsConstructor
public class MigrationSourceService {

    /** 2TB급으로 보는 경계(이 이상이면 s3mock 경고, D-14). */
    static final long LARGE_BYTES = 100L * 1024 * 1024 * 1024;
    static final int LIST_LIMIT = 1000;

    private final MigrationJobService jobs;
    private final StagingVolume staging;
    private final MigrationSourcePaths paths;
    private final MigrationSourceDetector detector;
    private final MigrationSecretCipher secrets;
    private final WikiImportApi wiki;
    private final ConfluenceDcClient dcClient;
    private final com.platform.migrationservice.wiki.WikiUploadClient uploads;
    private final com.platform.migrationservice.migration.blob.BlobTransferService transfer;

    public MigrationPreflightResponse preflight(long userId, MigrationPreflightRequest req) {
        jobs.requireGlobalAdminAccess(userId);
        List<Check> checks = new ArrayList<>();
        SourceFingerprint fingerprint = null;
        long expected = req.expectedBytes() == null ? 0 : req.expectedBytes();

        // 1. 스테이징
        StagingVolume.Usage usage = staging.usage();
        if (!staging.writable()) {
            checks.add(new Check("STAGING_NOT_WRITABLE", Level.BLOCK, "스테이징 디렉터리에 쓸 수 없습니다 — 볼륨 권한을 확인하세요"));
        } else if (usage.freeBytes() < Math.min(staging.maxBytes(), 1L << 30)) {
            checks.add(new Check("STAGING_LOW_SPACE", Level.BLOCK, "스테이징 볼륨 여유 공간이 부족합니다(%s 남음)"
                    .formatted(human(usage.freeBytes()))));
        } else if (usage.freeBytes() < staging.maxBytes()) {
            checks.add(new Check("STAGING_BELOW_LIMIT", Level.WARN, "스테이징 여유 공간(%s)이 상한(%s)보다 작습니다 — 대용량 첨부가 많으면 바이트 전송이 자주 멈춥니다"
                    .formatted(human(usage.freeBytes()), human(staging.maxBytes()))));
        } else {
            checks.add(new Check("STAGING_OK", Level.OK, "스테이징 볼륨 여유 %s".formatted(human(usage.freeBytes()))));
        }

        // 2. 위키 저장소
        try {
            Optional<WikiImportApi.StorageInfo> info = wiki.storageInfo(userId);
            if (info.isEmpty()) {
                checks.add(new Check("WIKI_STORAGE_UNKNOWN", Level.WARN, "위키 첨부 저장소 종류를 확인할 수 없습니다"));
            } else {
                WikiImportApi.StorageInfo storage = info.get();
                if (storage.emulator()) {
                    checks.add(new Check("WIKI_STORAGE_EMULATOR", expected >= LARGE_BYTES ? Level.WARN : Level.INFO,
                            "위키 저장소가 테스트용 에뮬레이터(s3mock)입니다 — 대용량 이관에는 MinIO 등 실제 S3 호환 저장소가 필요합니다"));
                } else {
                    checks.add(new Check("WIKI_STORAGE_OK", Level.OK, "위키 저장소: %s(업로드 %s)"
                            .formatted(storage.writeBackend(), storage.defaultUploadMode())));
                }
                if (storage.usableBytes() != null && expected > 0 && storage.usableBytes() < expected) {
                    checks.add(new Check("WIKI_STORAGE_LOW_SPACE", Level.BLOCK, "위키 첨부 저장소 여유(%s)가 예상 원본 크기(%s)보다 작습니다"
                            .formatted(human(storage.usableBytes()), human(expected))));
                }
                if (req.historyVersions() != null && storage.revisionKeepCount() != null
                        && req.historyVersions() > storage.revisionKeepCount() - 1) {
                    // 현재본 리비전도 보관 개수에 든다 — 지난 버전은 keep-count − 1까지(E-2.5).
                    checks.add(new Check("HISTORY_OVER_KEEP_COUNT", Level.BLOCK,
                            "옮길 지난 버전 수(%d)가 위키에 남길 수 있는 지난 버전 수(%d = 보관 %d − 현재본 1)보다 많습니다"
                                    .formatted(req.historyVersions(), storage.revisionKeepCount() - 1,
                                            storage.revisionKeepCount())));
                }
            }
            WikiUploadClient.Info upload = uploads.info(userId);
            if (!upload.legacy() && upload.presignOrigin() != null && upload.uploadModes().contains("presigned")) {
                if (transfer.presignReachable(upload)) {
                    checks.add(new Check("WIKI_PRESIGN_OK", Level.OK, "대용량 첨부는 저장소로 직접 보냅니다(presigned)"));
                } else {
                    checks.add(new Check("WIKI_PRESIGN_UNREACHABLE", Level.WARN,
                            "이관 엔진이 위키 저장소(" + upload.presignOrigin()
                                    + ")에 닿지 않습니다 — 대용량 첨부는 위키 중계(proxy)로 보내 느려질 수 있습니다"));
                }
            } else if (upload.legacy()) {
                checks.add(new Check("WIKI_UPLOAD_API_UNSUPPORTED", Level.BLOCK,
                        "위키가 이관 업로드 API를 지원하지 않습니다 — 위키를 최신으로 올리세요"));
            }
        } catch (MigrationStageException e) {
            checks.add(new Check("WIKI_UNAVAILABLE", Level.BLOCK, "위키에 연결할 수 없습니다"));
        }

        // 3. 원본
        switch (req.provider()) {
            case CONFLUENCE_DC -> {
                if (req.source() == null) {
                    checks.add(new Check("SOURCE_MISSING", Level.BLOCK, "원본 컨플루언스 접속 정보가 필요합니다"));
                } else {
                    requireSecretKey(checks);
                    try {
                        ConfluenceDcCredentials credentials = new ConfluenceDcCredentials(req.source().baseUrl(),
                                req.source().spaceKey(), req.source().token());
                        var probe = dcClient.probe(credentials);
                        checks.add(new Check("SOURCE_OK", Level.OK, "원본 스페이스: %s".formatted(probe.spaceName())));
                        if (probe.pageCount() != null && probe.pageCount() > 300_000) {
                            checks.add(new Check("SOURCE_LARGE_FOR_REST", Level.WARN,
                                    "페이지가 %,d건입니다 — REST 경로는 수 주가 걸립니다. 1차는 XML 백업 아카이브를 권장합니다"
                                            .formatted(probe.pageCount())));
                        }
                    } catch (IllegalArgumentException e) {
                        checks.add(new Check("SOURCE_INVALID", Level.BLOCK, e.getMessage()));
                    } catch (MigrationStageException e) {
                        checks.add(new Check("SOURCE_UNREACHABLE", Level.BLOCK, "원본 컨플루언스에 연결할 수 없습니다(" + e.getCode() + ")"));
                    }
                }
            }
            case CONFLUENCE_ARCHIVE, NOTION_EXPORT -> fingerprint = archive(req.provider(), req.location(), checks);
            case NOTION -> {
                if (req.notion() == null) {
                    checks.add(new Check("SOURCE_MISSING", Level.BLOCK, "노션 통합 토큰이 필요합니다"));
                } else {
                    requireSecretKey(checks);
                    checks.add(new Check("SOURCE_NOT_PROBED", Level.INFO, "노션 API 연결 확인은 잡 실행 때 합니다"));
                }
            }
        }
        boolean blocked = checks.stream().anyMatch(c -> c.level() == Level.BLOCK);
        return new MigrationPreflightResponse(blocked, checks, fingerprint == null ? null
                : new MigrationPreflightResponse.Fingerprint(
                        fingerprint.provider() == null ? null : fingerprint.provider().name(), fingerprint.format(),
                        fingerprint.supported(), fingerprint.reason(), fingerprint.details()));
    }

    public MigrationArchiveListResponse listArchives(long userId, String relative) {
        jobs.requireGlobalAdminAccess(userId);
        if (!paths.rootExists()) {
            return new MigrationArchiveListResponse(false, "", List.of(), false);
        }
        Path dir = relative == null || relative.isBlank() ? paths.root() : paths.resolve(relative);
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException("디렉터리가 아닙니다: " + relative);
        }
        List<MigrationArchiveEntry> entries = new ArrayList<>();
        boolean truncated = false;
        try (Stream<Path> list = Files.list(dir)) {
            List<Path> children = list.sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
            for (Path child : children) {
                if (entries.size() >= LIST_LIMIT) {
                    truncated = true;
                    break;
                }
                String name = child.getFileName().toString();
                if (name.startsWith(".")) {
                    continue;
                }
                BasicFileAttributes attributes = Files.readAttributes(child, BasicFileAttributes.class);
                boolean isDir = attributes.isDirectory();
                if (!isDir && !name.toLowerCase().endsWith(".zip")) {
                    continue;
                }
                entries.add(new MigrationArchiveEntry(name, paths.relativize(child.toRealPath()),
                        isDir ? MigrationArchiveEntry.Type.DIRECTORY : MigrationArchiveEntry.Type.FILE,
                        isDir ? 0 : attributes.size(), attributes.lastModifiedTime().toInstant()));
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("원본 디렉터리를 읽을 수 없습니다");
        }
        return new MigrationArchiveListResponse(true, paths.relativize(dir), entries, truncated);
    }

    /** 노션 내보내기 S3 원본 거부 문구 — 프리플라이트와 잡 생성이 같은 말을 한다. */
    public static final String NOTION_S3_UNSUPPORTED =
            "노션 내보내기의 S3 원본은 아직 지원하지 않습니다 — 서버 경로(마운트)에 내보내기 파일을 두고 지정하세요";

    static boolean hasS3Part(MigrationLocationRequest location) {
        return location.parts() != null && location.parts().stream()
                .anyMatch(part -> part.uri() != null && !part.uri().isBlank());
    }

    private SourceFingerprint archive(MigrationProvider provider, MigrationLocationRequest location, List<Check> checks) {
        if (location == null) {
            checks.add(new Check("SOURCE_MISSING", Level.BLOCK, "원본 아카이브 위치(서버 경로 또는 S3 URI)가 필요합니다"));
            return null;
        }
        if (location.kind() == MigrationLocationRequest.Kind.S3 || hasS3Part(location)) {
            if (provider == MigrationProvider.NOTION_EXPORT) {
                // 노션 내보내기 S3 읽기는 아직 없다(BE3 Range 리더 병합 뒤) — 만들고 시작해도 실행마다 영구 실패하므로 여기서 막는다
                checks.add(new Check("SOURCE_UNSUPPORTED", Level.BLOCK, NOTION_S3_UNSUPPORTED));
                return null;
            }
            if (location.credentials() != null) {
                requireSecretKey(checks);
            }
            checks.add(new Check("SOURCE_S3_NOT_PROBED", Level.INFO, "S3 원본은 잡 실행 때 접근을 확인합니다"));
            return null;
        }
        if (!paths.rootExists()) {
            checks.add(new Check("SOURCE_ROOT_MISSING", Level.BLOCK,
                    "서버에 원본 디렉터리(MIGRATION_SOURCE_DIR)가 마운트돼 있지 않습니다"));
            return null;
        }
        Path file;
        try {
            file = paths.resolve(location.path());
        } catch (IllegalArgumentException e) {
            checks.add(new Check("SOURCE_PATH_INVALID", Level.BLOCK, e.getMessage()));
            return null;
        }
        SourceFingerprint fingerprint = detector.detect(file);
        if (!fingerprint.supported()) {
            checks.add(new Check("SOURCE_UNSUPPORTED", Level.BLOCK, fingerprint.reason()));
        } else if (fingerprint.provider() != provider) {
            checks.add(new Check("SOURCE_PROVIDER_MISMATCH", Level.BLOCK,
                    "선택한 원본 종류와 아카이브 내용이 다릅니다(감지: %s)".formatted(fingerprint.format())));
        } else {
            checks.add(new Check("SOURCE_OK", Level.OK, "원본 아카이브: %s".formatted(fingerprint.format())));
            if ("true".equals(fingerprint.details().get("cloud"))) {
                checks.add(new Check("SOURCE_CLOUD_BACKUP", Level.WARN,
                        "컨플루언스 Cloud 백업입니다 — 지원은 best-effort입니다(Atlassian이 Cloud XML 내보내기 지원을 종료)"));
            }
        }
        return fingerprint;
    }

    private void requireSecretKey(List<Check> checks) {
        if (!secrets.isConfigured()) {
            checks.add(new Check("SECRET_KEY_MISSING", Level.BLOCK,
                    "이관 비밀 키(MIGRATION_SECRET_KEY)가 설정되지 않아 원본 자격증명을 저장할 수 없습니다"));
        }
    }

    static String human(long bytes) {
        if (bytes < 1024) {
            return bytes + "B";
        }
        String[] units = {"KB", "MB", "GB", "TB", "PB"};
        double value = bytes;
        int unit = -1;
        while (value >= 1024 && unit < units.length - 1) {
            value /= 1024;
            unit++;
        }
        return String.format("%.1f%s", value, units[unit]);
    }
}
