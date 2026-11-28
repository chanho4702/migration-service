package com.platform.migrationservice.migration.confluence.archive.engine;

import com.platform.migrationservice.migration.confluence.archive.ArchiveIssue;
import com.platform.migrationservice.migration.confluence.archive.ConfluenceArchiveReader;
import com.platform.migrationservice.migration.confluence.archive.ExportDescriptor;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchivePageSummary;
import com.platform.migrationservice.migration.discovery.DiscoveredItem;
import com.platform.migrationservice.migration.discovery.DiscoveryContext;
import com.platform.migrationservice.migration.discovery.MigrationDiscoverySource;
import com.platform.migrationservice.migration.model.MigrationIssueSeverity;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSpaceMapping;
import com.platform.migrationservice.migration.repository.MigrationSpaceMappingRepository;
import com.platform.migrationservice.migration.worker.MigrationJobIssueWriter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 컨플루언스 XML 아카이브 발견(W4 → X-2). entities.xml 색인을 id 순서로 흘려 원장에 넣는다 — 원본 요청은 0이다.
 *
 * <p>순회 축 하나: {@code pages}. 커서는 "마지막으로 흘린 content id"다. 색인 순회가 id 순서라 재개하면 그
 * 다음 id부터 잇는다(첫 실행이 색인을 만든다 — 지문이 같으면 다시 만들지 않는다).</p>
 *
 * <p><b>원장 키·지문은 DC REST 경로와 같다</b>: externalObjectId = content id, sourceChecksum = sha256(id:version).
 * RESOLVE도 DC handler에 위임해 object map을 CONFLUENCE_DC 이름공간으로 쓰므로, 아카이브로 1차를 옮기고
 * 같은 sourceInstanceId로 DC 잡(델타)을 돌리면 버전이 같은 문서는 건너뛰고 오른 문서만 갱신된다.</p>
 *
 * <p>사이트 내보내기에서 스페이스 매핑이 있으면 매핑된 스페이스만 발견한다(나머지는 이슈 하나로 알린다).</p>
 */
@Component
@RequiredArgsConstructor
public class ConfluenceArchiveDiscoverySource implements MigrationDiscoverySource {

    static final String PAGES = "pages";
    private static final int BATCH = 1_000;

    private final ConfluenceArchiveSessions sessions;
    private final MigrationSpaceMappingRepository spaceMappings;
    private final MigrationJobIssueWriter jobIssues;

    @Override
    public MigrationProvider provider() {
        return MigrationProvider.CONFLUENCE_ARCHIVE;
    }

    @Override
    public void discover(DiscoveryContext context) {
        if (context.isDone(PAGES)) {
            return;
        }
        try (ConfluenceArchiveSessions.Lease lease = sessions.lease(context.jobId(), context.source())) {
            discover(context, lease.reader());
        }
    }

    private void discover(DiscoveryContext context, ConfluenceArchiveReader reader) {
        String after = context.cursor(PAGES).orElse(null);
        if (after == null) {
            ExportDescriptor d = reader.descriptor();
            context.recordSourceName("컨플루언스 " + (d.cloud() ? "Cloud " : "") + "XML 내보내기("
                    + (d.scope() == ExportDescriptor.Scope.SPACE ? String.join(",", d.spaceKeys()) : "사이트") + ")");
            for (ArchiveIssue issue : reader.scanIssues()) {
                jobIssues.record(context.jobId(), issue.severity(), issue.code(),
                        issue.ref() == null || issue.ref().isBlank() ? "archive" : issue.ref());
            }
        }
        Set<String> mapped = new LinkedHashSet<>();
        for (MigrationSpaceMapping m : spaceMappings.findByKeyJobIdOrderByKeySourceSpaceKeyAsc(context.jobId())) {
            mapped.add(m.getKey().getSourceSpaceKey());
        }

        List<DiscoveredItem> batch = new ArrayList<>(BATCH);
        String[] last = {after};
        Set<String> skippedSpaces = new LinkedHashSet<>();
        try {
            reader.forEachPageAfter(null, after, summary -> {
                last[0] = summary.id();
                if (!mapped.isEmpty() && !mapped.contains(summary.spaceKey())) {
                    if (skippedSpaces.size() < 100) {
                        skippedSpaces.add(summary.spaceKey());
                    }
                } else {
                    batch.add(item(summary));
                }
                if (batch.size() >= BATCH) {
                    flush(context, batch, last[0]);
                }
            });
        } catch (Stop stop) {
            return;
        }
        for (String space : skippedSpaces) {
            jobIssues.record(context.jobId(), MigrationIssueSeverity.INFO, ConfluenceArchiveIssues.SPACE_NOT_MAPPED,
                    "space:" + space);
        }
        if (!batch.isEmpty()) {
            context.accept(PAGES, last[0], List.copyOf(batch));
        }
        context.markDone(PAGES, last[0] == null ? "" : last[0]);
    }

    private static void flush(DiscoveryContext context, List<DiscoveredItem> batch, String cursor) {
        if (!context.keepGoing()) {
            throw new Stop();
        }
        context.accept(PAGES, cursor, List.copyOf(batch));
        batch.clear();
    }

    static DiscoveredItem item(ArchivePageSummary page) {
        return new DiscoveredItem(page.id(), String.valueOf(page.version()), checksum(page.id(), page.version()),
                "archive:" + page.type() + "/" + page.id(), page.parentId(), page.position());
    }

    /** DC 발견({@code ConfluenceDcDiscoverySource.checksumOf})과 같은 식 — 델타가 같은 문서를 알아보는 근거다. */
    static String checksum(String id, int version) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((id + ":" + version).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class Stop extends RuntimeException {
        private Stop() {
            super(null, null, false, false);
        }
    }
}
