package com.platform.migrationservice.migration.notion.engine;

import com.platform.migrationservice.migration.discovery.DiscoveredItem;
import com.platform.migrationservice.migration.discovery.DiscoveryContext;
import com.platform.migrationservice.migration.discovery.MigrationDiscoverySource;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.normalization.MigrationNormalizationIssue;
import com.platform.migrationservice.migration.notion.export.NotionExportPageRef;
import com.platform.migrationservice.migration.worker.MigrationJobIssueWriter;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * 노션 HTML 내보내기 발견(W7 → X-2). 중앙 디렉터리만 읽어 페이지를 원장에 흘린다 — 본문은 EXTRACT가 읽는다.
 *
 * <p>순회 축 하나: {@code pages}. 커서는 "지금까지 흘린 페이지 수"다. {@link NotionExportScanner#forEachPage}는
 * 같은 아카이브에서 늘 같은 순서로 흐르므로(중앙 디렉터리 순서), 재개할 때 그 수만큼 건너뛰면 된다.</p>
 *
 * <p>항목 키는 파일명의 32hex(없으면 경로 합성 id)다. 노션 페이지 id의 정본은 HTML {@code <article id>}인데,
 * 그것을 알려면 모든 HTML을 읽어야 한다(2TB에서 발견이 본문 읽기가 된다). 그래서 원장 키는 후보로 두고,
 * object map(API 델타와 공유하는 키)은 RESOLVE가 정규화 결과의 article id로 쓴다(AC-8.2, BE4 보고 §4-3).
 * 부모 해석은 원장 키끼리 하므로 두 값이 달라도 계층은 깨지지 않는다.</p>
 */
@Component
@ConditionalOnProperty(name = "platform.migration.notion.handlers-enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class NotionExportDiscoverySource implements MigrationDiscoverySource {

    static final String PAGES = "pages";
    private static final int BATCH = 500;

    private final NotionExportSessions sessions;
    private final MigrationJobIssueWriter jobIssues;

    @Override
    public MigrationProvider provider() {
        return MigrationProvider.NOTION_EXPORT;
    }

    @Override
    public void discover(DiscoveryContext context) {
        if (context.isDone(PAGES)) {
            return;
        }
        // 빌린 동안은 다른 잡의 세션 정리가 이 아카이브를 닫지 못한다(Codex 63)
        try (NotionExportSessions.Lease lease = sessions.lease(context.jobId(), context.source())) {
            discover(context, lease.session());
        }
    }

    private void discover(DiscoveryContext context, NotionExportSessions.Session session) {
        long skip = context.cursor(PAGES).map(Long::parseLong).orElse(0L);
        if (skip == 0) {
            context.recordSourceName("노션 내보내기(" + session.summary().pages() + "페이지, 파트 "
                    + session.summary().parts() + "개)");
            for (MigrationNormalizationIssue issue : session.summary().issues()) {
                jobIssues.record(context.jobId(), issue.severity(), issue.code(), issue.sourcePath());
            }
        }
        long[] seen = {0};
        List<DiscoveredItem> batch = new ArrayList<>(BATCH);
        try {
            sessions.scanner().forEachPage(session.archive(), session.index(), ref -> {
                seen[0]++;
                if (seen[0] <= skip) {
                    return;
                }
                batch.add(item(ref));
                if (batch.size() >= BATCH) {
                    flush(context, batch, seen[0]);
                }
            });
        } catch (Stop stop) {
            return;
        } catch (IOException exception) {
            throw new MigrationStageException(NotionIssues.EXPORT_IO, true, exception);
        }
        if (!batch.isEmpty()) {
            flush(context, batch, seen[0]);
        }
        context.markDone(PAGES, String.valueOf(seen[0]));
    }

    private static void flush(DiscoveryContext context, List<DiscoveredItem> batch, long position) {
        if (!context.keepGoing()) {
            throw new Stop();
        }
        context.accept(PAGES, String.valueOf(position), List.copyOf(batch));
        batch.clear();
    }

    static DiscoveredItem item(NotionExportPageRef ref) {
        String locator = ref.locator().toLocatorString();
        return new DiscoveredItem(ref.pageId(),
                "export:" + Long.toHexString(ref.locator().crc32()) + ":" + ref.locator().size(),
                sha256(ref.path() + "|" + locator), locator, ref.parentId(), null);
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /** 잡 취소·lease 상실 — 흐르던 순회를 즉시 끊는다. */
    private static final class Stop extends RuntimeException {
        private Stop() {
            super(null, null, false, false);
        }
    }
}
