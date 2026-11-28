package com.platform.migrationservice.migration.confluence.dc;

import com.platform.migrationservice.migration.discovery.DiscoveredItem;
import com.platform.migrationservice.migration.discovery.DiscoveryContext;
import com.platform.migrationservice.migration.discovery.MigrationDiscoverySource;
import com.platform.migrationservice.migration.model.MigrationItem;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/**
 * 컨플루언스 DC REST 발견(감사 S-22·S-23 대응). 전부 모으지 않고 목록 한 묶음(기본 100건)마다 원장에
 * 흘리고 커서(start 오프셋)를 같은 트랜잭션에 남긴다. 상한이 없다.
 *
 * <p>순회 축:
 * <ol>
 *   <li>{@code page} — 페이지 목록(ancestors 포함)</li>
 *   <li>{@code blogpost} — 블로그 글(트리 밖)</li>
 *   <li>{@code siblings} — 원본 형제 순서(M2). 원장의 parent_external_id를 키셋으로 훑어 부모마다
 *       {@code child/page}를 부른다(64 #13): 묶음마다 바로 원장에 적고(형제 전체를 메모리에 모으지 않는다), 부모마다
 *       커서를 남긴다. 일시 장애는 몇 번 다시 해 보고 그래도 안 되면 발견 실패로 올린다(커서는 그 부모 앞 — 이어서
 *       돌면 그 부모부터). 부모가 사라졌거나 권한이 없는 영구 실패만 그 부모를 건너뛴다(발견 순서로 대신).
 *       REST 경로의 부모별 호출은 구조상 남는다 — 대량 이관은 XML 아카이브 경로가 순서를 함께 준다.</li>
 * </ol>
 * 오프셋 페이지네이션은 운영 중인 원본에서 밀림이 생길 수 있다(S-25) — 대량 1차는 아카이브를 권하고,
 * REST 발견 뒤의 누락은 델타(W6)가 메운다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ConfluenceDcDiscoverySource implements MigrationDiscoverySource {

    static final String PAGES = "page";
    static final String BLOGS = "blogpost";
    static final String SIBLINGS = "siblings";
    private static final String ROOT = "\u0000root";
    private static final int PARENT_BATCH = 100;

    private final ConfluenceDcClient client;
    private final JdbcTemplate jdbc;

    @Override
    public MigrationProvider provider() {
        return MigrationProvider.CONFLUENCE_DC;
    }

    @Override
    public void discover(DiscoveryContext context) {
        MigrationSource source = context.source();
        if (source == null || source.getBaseUrl() == null || source.getAuthToken() == null) {
            throw new IllegalArgumentException("이 작업에는 원본 정보가 없습니다");
        }
        ConfluenceDcCredentials credentials = new ConfluenceDcCredentials(
                source.getBaseUrl(), source.getSpaceKey(), source.getAuthToken());
        if (!context.isDone(PAGES) && context.cursor(PAGES).isEmpty()) {
            context.recordSourceName(client.probe(credentials).spaceName());
        }
        if (!walk(context, PAGES, start -> client.listPages(credentials, start))) {
            return;
        }
        if (!walk(context, BLOGS, start -> client.listBlogPosts(credentials, start))) {
            return;
        }
        siblingOrders(context, credentials);
    }

    private boolean walk(DiscoveryContext context, String key, java.util.function.IntFunction<ConfluenceContentPage> fetch) {
        if (context.isDone(key)) {
            return true;
        }
        int start = context.cursor(key).map(Integer::parseInt).orElse(0);
        while (true) {
            if (!context.keepGoing()) {
                return false;
            }
            ConfluenceContentPage page = fetch.apply(start);
            List<ConfluenceContentSummary> results = new ArrayList<>(page.results());
            // 같은 묶음 안에서는 얕은 것부터 넣어 부모가 먼저 처리되기 쉽게 한다. 순서가 어긋나도 RESOLVE의
            // 부모 대기(DEFERRED)가 트리를 지킨다 — 이것은 대기를 줄이는 최적화일 뿐이다.
            results.sort(Comparator.comparingInt(ConfluenceContentSummary::depth));
            List<DiscoveredItem> batch = new ArrayList<>(results.size());
            for (ConfluenceContentSummary summary : results) {
                String parent = summary.ancestors().isEmpty() ? null
                        : summary.ancestors().get(summary.ancestors().size() - 1);
                batch.add(new DiscoveredItem(summary.id(), String.valueOf(summary.version()), checksumOf(summary),
                        "dc:content/" + summary.id(), parent, null));
            }
            int next = start + page.results().size();
            if (!page.hasMore() || page.results().isEmpty()) {
                if (!batch.isEmpty()) {
                    context.accept(key, String.valueOf(next), batch);
                }
                context.markDone(key, String.valueOf(next));
                return true;
            }
            context.accept(key, String.valueOf(next), batch);
            start = next;
        }
    }

    private void siblingOrders(DiscoveryContext context, ConfluenceDcCredentials credentials) {
        if (context.isDone(SIBLINGS)) {
            return;
        }
        String after = context.cursor(SIBLINGS).orElse(null);
        if (after == null) {
            applyOrders(context, credentials, ROOT);
            after = "";
            context.accept(SIBLINGS, after, List.of());
        }
        while (context.keepGoing()) {
            List<String> parents = jdbc.queryForList("""
                    SELECT DISTINCT parent_external_id FROM migration_item
                     WHERE job_id = ? AND parent_external_id IS NOT NULL AND parent_external_id > ?
                     ORDER BY parent_external_id LIMIT ?
                    """, String.class, context.jobId(), after, PARENT_BATCH);
            if (parents.isEmpty()) {
                context.markDone(SIBLINGS, after);
                return;
            }
            for (String parent : parents) {
                if (!context.keepGoing()) {
                    return;
                }
                applyOrders(context, credentials, parent);
                after = parent;
                context.accept(SIBLINGS, after, List.of()); // 부모마다 체크포인트(실패해도 그 부모부터 잇는다)
            }
        }
    }

    static final int TRANSIENT_RETRIES = 3;

    /**
     * 한 부모의 자식 순서를 원장에 적는다 — 묶음(page)마다 바로 적어 메모리는 묶음 크기로 일정하다. 일시 장애는
     * {@link #TRANSIENT_RETRIES}번까지 다시 하고, 속도 제한은 발견 루프에 맡긴다(같은 커서에서 잇는다).
     */
    private void applyOrders(DiscoveryContext context, ConfluenceDcCredentials credentials, String parent) {
        int start = 0;
        while (true) {
            ConfluenceContentPage page;
            try {
                page = listWithRetry(credentials, parent, start);
            } catch (com.platform.migrationservice.migration.worker.MigrationStageException stage) {
                if (stage.isRetryable()) {
                    throw stage; // 일시 장애가 계속된다 — 삼키면 순서가 영구히 빠진다(이어서 돌면 이 부모부터)
                }
                log.warn("원본 형제 순서를 읽지 못했다(영구) — 발견 순서로 대신한다: parent={} code={}",
                        ROOT.equals(parent) ? "root" : parent, stage.getCode());
                return;
            }
            List<ConfluenceContentSummary> results = page.results();
            if (!results.isEmpty()) {
                writeOrders(context, results, start);
            }
            if (!page.hasMore() || results.isEmpty()) {
                return;
            }
            start += results.size();
        }
    }

    private ConfluenceContentPage listWithRetry(ConfluenceDcCredentials credentials, String parent, int start) {
        for (int attempt = 1; ; attempt++) {
            try {
                return ROOT.equals(parent)
                        ? client.listRootPages(credentials, start)
                        : client.listChildPages(credentials, parent, start);
            } catch (com.platform.migrationservice.migration.worker.MigrationStageException stage) {
                if (!stage.isRetryable() || stage.isDeferral() || attempt >= TRANSIENT_RETRIES) {
                    throw stage;
                }
                try {
                    Thread.sleep(500L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw stage;
                }
            }
        }
    }

    private void writeOrders(DiscoveryContext context, List<ConfluenceContentSummary> siblings, int offset) {
        String[] keys = new String[siblings.size()];
        Integer[] orders = new Integer[siblings.size()];
        for (int i = 0; i < siblings.size(); i++) {
            keys[i] = MigrationItem.sourceKeyFor(siblings.get(i).id());
            orders[i] = offset + i;
        }
        jdbc.execute((java.sql.Connection con) -> {
            try (var ps = con.prepareStatement("""
                    UPDATE migration_item m SET sibling_order = d.o, updated_at = now(), lock_version = m.lock_version + 1
                      FROM unnest(?::text[], ?::int[]) AS d(k, o)
                     WHERE m.job_id = ? AND m.source_key = d.k AND m.sibling_order IS DISTINCT FROM d.o
                    """)) {
                ps.setArray(1, con.createArrayOf("text", keys));
                ps.setArray(2, con.createArrayOf("int", orders));
                ps.setLong(3, context.jobId());
                return ps.executeUpdate();
            }
        });
    }

    /** 발견 때의 원본 상태 지문. 버전이 오르면 값이 달라져 재이관이 갱신으로 이어진다. */
    static String checksumOf(ConfluenceContentSummary page) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest((page.id() + ":" + page.version())
                    .getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }
}
