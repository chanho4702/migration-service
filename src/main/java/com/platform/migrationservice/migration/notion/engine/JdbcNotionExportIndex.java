package com.platform.migrationservice.migration.notion.engine;

import com.platform.migrationservice.migration.notion.export.NotionExportIndex;
import com.platform.migrationservice.migration.notion.export.ZipEntryLocator;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 원장 색인({@code migration_archive_entry}, job 파티션) — {@link NotionExportIndex}의 운영 구현.
 *
 * <p><b>쓰기</b>(색인을 만드는 한 노드): {@code put*}은 버퍼에 쌓고 1,000건마다 {@code unnest} 배열 INSERT 한 번으로
 * 내보낸다({@code ON CONFLICT DO NOTHING} — 먼저 넣은 파트가 이긴다, 메모리 구현과 같은 규칙). 내보낼 때마다
 * {@code onFlush}(빌드 lease 연장)를 부른다 — lease를 잃었으면 거기서 예외가 나 빌드가 멈춘다. 그래서 중복은
 * {@code put*} 반환값이 아니라 {@link #flush()} 뒤의 {@link #duplicates()}로 안다.</p>
 *
 * <p><b>읽기</b>(모든 노드): 경로 하나는 PK 조회 한 번 + 작은 LRU(기본 4,096 — 한 페이지의 링크·첨부를 몇 번씩 묻는
 * 정규화가 같은 행을 다시 읽지 않게). 여러 경로는 {@code path_key = ANY(?)} 한 번. 힙은 엔트리 수와 무관하다.</p>
 */
public final class JdbcNotionExportIndex implements NotionExportIndex {

    static final int BATCH = 1_000;
    private static final int CACHE = 4_096;

    private final JdbcTemplate jdbc;
    private final long jobId;
    private final Runnable onFlush;
    private final List<Row> pending = new ArrayList<>(BATCH);
    private final List<String[]> sitemap = new ArrayList<>();
    private final Map<String, Optional<Row>> cache = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Optional<Row>> eldest) {
            return size() > CACHE;
        }
    };
    private long pages;
    private long assets;
    private long offered;
    private long duplicates;

    /** 쓰기용 — 빌드하는 노드. */
    public static JdbcNotionExportIndex writer(JdbcTemplate jdbc, long jobId, Runnable onFlush) {
        return new JdbcNotionExportIndex(jdbc, jobId, onFlush, 0, 0);
    }

    /** 읽기용 — 수는 색인 상태 행에서 받는다. */
    public static JdbcNotionExportIndex reader(JdbcTemplate jdbc, long jobId, long pages, long assets) {
        return new JdbcNotionExportIndex(jdbc, jobId, () -> {
        }, pages, assets);
    }

    private JdbcNotionExportIndex(JdbcTemplate jdbc, long jobId, Runnable onFlush, long pages, long assets) {
        this.jdbc = jdbc;
        this.jobId = jobId;
        this.onFlush = onFlush;
        this.pages = pages;
        this.assets = assets;
    }

    private record Row(String key, String path, ZipEntryLocator locator, String kind, String pageId,
                       boolean synthetic, String sitemapParent) {
    }

    @Override
    public boolean putPage(String path, String pageId, boolean syntheticId, ZipEntryLocator locator) {
        buffer(new Row(key(path), path, locator, "PAGE", pageId, syntheticId, null));
        return true;
    }

    @Override
    public boolean putAsset(String path, ZipEntryLocator locator) {
        buffer(new Row(key(path), path, locator, "ASSET", null, false, null));
        return true;
    }

    private void buffer(Row row) {
        pending.add(row);
        offered++;
        if (pending.size() >= BATCH) {
            flushEntries();
        }
    }

    @Override
    public void setSitemapParent(String childPath, String parentPageId) {
        sitemap.add(new String[]{key(childPath), parentPageId});
        if (sitemap.size() >= BATCH) {
            flushSitemap();
        }
    }

    @Override
    public void flush() {
        flushEntries();
        flushSitemap();
    }

    @Override
    public long duplicates() {
        return duplicates;
    }

    @Override
    public long pageCount() {
        return pages;
    }

    @Override
    public long assetCount() {
        return assets;
    }

    /** 이번 빌드가 색인에 넣으려 한 엔트리 수(중복 포함). */
    public long offered() {
        return offered;
    }

    @Override
    public Optional<PageEntry> page(String path) {
        return lookup(path).filter(row -> "PAGE".equals(row.kind())).map(JdbcNotionExportIndex::toPage);
    }

    @Override
    public Optional<ZipEntryLocator> asset(String path) {
        return lookup(path).filter(row -> "ASSET".equals(row.kind())).map(Row::locator);
    }

    @Override
    public Map<String, PageEntry> pages(Collection<String> paths) {
        Map<String, PageEntry> found = new HashMap<>();
        if (paths.isEmpty()) {
            return found;
        }
        Map<String, String> byKey = new HashMap<>();
        for (String path : paths) {
            byKey.put(key(path), path);
        }
        String[] keys = byKey.keySet().toArray(String[]::new);
        jdbc.execute((Connection con) -> {
            try (PreparedStatement ps = con.prepareStatement(SELECT + " AND path_key = ANY(?) AND kind = 'PAGE'")) {
                ps.setLong(1, jobId);
                ps.setArray(2, con.createArrayOf("text", keys));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Row row = row(rs);
                        String path = byKey.get(row.key());
                        if (path != null && path.equals(row.path())) {
                            found.put(path, toPage(row));
                        }
                    }
                }
            }
            return null;
        });
        return found;
    }

    private static final String SELECT = """
            SELECT path_key, path, part, local_header_offset, compressed_size, size, method, crc32, kind, page_id,
                   synthetic_id, sitemap_parent_id
              FROM migration_archive_entry
             WHERE job_id = ?""";

    private Optional<Row> lookup(String path) {
        synchronized (cache) {
            Optional<Row> cached = cache.get(path);
            if (cached != null) {
                return cached;
            }
        }
        List<Row> rows = jdbc.query(SELECT + " AND path_key = ?", (rs, n) -> row(rs), jobId, key(path));
        // 해시 충돌은 사실상 없지만, 경로 원문을 대조해 남의 엔트리를 내주지 않는다
        Optional<Row> found = rows.stream().filter(row -> path.equals(row.path())).findFirst();
        synchronized (cache) {
            cache.put(path, found);
        }
        return found;
    }

    private void flushEntries() {
        if (pending.isEmpty()) {
            return;
        }
        int n = pending.size();
        String[] keys = new String[n];
        String[] paths = new String[n];
        Integer[] parts = new Integer[n];
        Long[] offsets = new Long[n];
        Long[] compressed = new Long[n];
        Long[] sizes = new Long[n];
        Integer[] methods = new Integer[n];
        Long[] crcs = new Long[n];
        String[] kinds = new String[n];
        String[] pageIds = new String[n];
        Boolean[] synthetic = new Boolean[n];
        for (int i = 0; i < n; i++) {
            Row row = pending.get(i);
            keys[i] = row.key();
            paths[i] = row.path();
            parts[i] = row.locator().part();
            offsets[i] = row.locator().localHeaderOffset();
            compressed[i] = row.locator().compressedSize();
            sizes[i] = row.locator().size();
            methods[i] = row.locator().method();
            crcs[i] = row.locator().crc32();
            kinds[i] = row.kind();
            pageIds[i] = row.pageId();
            synthetic[i] = row.synthetic();
        }
        long[] inserted = jdbc.execute((Connection con) -> {
            try (PreparedStatement ps = con.prepareStatement("""
                    WITH ins AS (
                        INSERT INTO migration_archive_entry (job_id, path_key, path, part, local_header_offset,
                                                             compressed_size, size, method, crc32, kind, page_id,
                                                             synthetic_id)
                        SELECT ?, d.k, d.p, d.part, d.o, d.c, d.s, d.m, d.crc, d.kind, d.pid, d.syn
                          FROM unnest(?::text[], ?::text[], ?::int[], ?::bigint[], ?::bigint[], ?::bigint[],
                                      ?::smallint[], ?::bigint[], ?::text[], ?::text[], ?::boolean[])
                               WITH ORDINALITY AS d(k, p, part, o, c, s, m, crc, kind, pid, syn, ord)
                         ORDER BY d.ord
                        ON CONFLICT (job_id, path_key) DO NOTHING
                        RETURNING kind)
                    SELECT count(*) FILTER (WHERE kind = 'PAGE'), count(*) FILTER (WHERE kind = 'ASSET') FROM ins
                    """)) {
                ps.setLong(1, jobId);
                ps.setArray(2, array(con, "text", keys));
                ps.setArray(3, array(con, "text", paths));
                ps.setArray(4, array(con, "integer", parts));
                ps.setArray(5, array(con, "bigint", offsets));
                ps.setArray(6, array(con, "bigint", compressed));
                ps.setArray(7, array(con, "bigint", sizes));
                ps.setArray(8, array(con, "smallint", methods));
                ps.setArray(9, array(con, "bigint", crcs));
                ps.setArray(10, array(con, "text", kinds));
                ps.setArray(11, array(con, "text", pageIds));
                ps.setArray(12, array(con, "boolean", synthetic));
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return new long[]{rs.getLong(1), rs.getLong(2)};
                }
            }
        });
        pages += inserted[0];
        assets += inserted[1];
        duplicates += n - inserted[0] - inserted[1];
        pending.clear();
        onFlush.run();
    }

    private void flushSitemap() {
        if (sitemap.isEmpty()) {
            return;
        }
        String[] keys = sitemap.stream().map(pair -> pair[0]).toArray(String[]::new);
        String[] parents = sitemap.stream().map(pair -> pair[1]).toArray(String[]::new);
        jdbc.execute((Connection con) -> {
            try (PreparedStatement ps = con.prepareStatement("""
                    UPDATE migration_archive_entry e
                       SET sitemap_parent_id = d.parent
                      FROM unnest(?::text[], ?::text[]) AS d(k, parent)
                     WHERE e.job_id = ? AND e.path_key = d.k AND e.kind = 'PAGE'
                    """)) {
                ps.setArray(1, array(con, "text", keys));
                ps.setArray(2, array(con, "text", parents));
                ps.setLong(3, jobId);
                return ps.executeUpdate();
            }
        });
        sitemap.clear();
        onFlush.run();
    }

    private static Row row(ResultSet rs) throws SQLException {
        ZipEntryLocator locator = new ZipEntryLocator(rs.getInt("part"), rs.getLong("local_header_offset"),
                rs.getLong("compressed_size"), rs.getLong("size"), rs.getInt("method"), rs.getLong("crc32"));
        return new Row(rs.getString("path_key").trim(), rs.getString("path"), locator, rs.getString("kind"),
                rs.getString("page_id"), rs.getBoolean("synthetic_id"), rs.getString("sitemap_parent_id"));
    }

    private static PageEntry toPage(Row row) {
        return new PageEntry(row.pageId(), row.synthetic(), row.locator(), row.sitemapParent());
    }

    private static Array array(Connection con, String type, Object[] values) throws SQLException {
        return con.createArrayOf(type, values);
    }

    static String key(String path) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(path.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
