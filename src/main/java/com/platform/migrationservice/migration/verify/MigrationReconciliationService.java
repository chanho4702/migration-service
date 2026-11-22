package com.platform.migrationservice.migration.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.migrationservice.migration.ImportKeys;
import com.platform.migrationservice.migration.ledger.MigrationCounters;
import com.platform.migrationservice.migration.ledger.MigrationIssueRecorder;
import com.platform.migrationservice.migration.model.MigrationIssueSeverity;
import com.platform.migrationservice.migration.model.MigrationItemStatus;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.wiki.WikiImportApi;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongFunction;

/**
 * 잡 대조 리포트(W5, 10_planner_spec §C-7 · E-2.14). 원본 인벤토리(발견 수) / 원장(DONE·데드레터·건너뜀) /
 * 위키 실측 세 줄을 문서·첨부·바이트로 견준다.
 *
 * <p>위키 실측은 {@code imported-pages}·{@code imported-attachments} 키셋을 대상 id 순서로 읽어 엔진 원장(같은 순서의
 * 인덱스 순회)과 <b>병합 조인</b>한다 — 어느 쪽도 메모리에 모으지 않으므로 300만 문서에서도 힙이 일정하다.
 * 원장에는 있는데 위키에 없는 것(유실)과 크기·sha256이 다른 첨부는 {@code RECONCILIATION_GAP}(ERROR) 이슈로,
 * 위키에만 있는 이 원본 계열의 문서(고아)는 {@code RECONCILIATION_ORPHAN}(WARNING)으로 남긴다.
 *
 * <p>대규모 잡은 수천 번 위키를 부르므로 비동기로 돈다 — 요청은 시작만 하고 결과는 {@code migration_reconciliation}에서 읽는다.
 */
@Service
@Slf4j
public class MigrationReconciliationService {

    public static final String GAP = "RECONCILIATION_GAP";
    public static final String ORPHAN = "RECONCILIATION_ORPHAN";
    static final int PAGE = 500;

    private final JdbcTemplate jdbc;
    private final WikiImportApi wiki;
    private final MigrationCounters counters;
    private final MigrationIssueRecorder issues;
    private final MigrationJobRepository jobs;
    private final ObjectMapper json;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "migration-reconciliation");
        thread.setDaemon(true);
        return thread;
    });

    public MigrationReconciliationService(JdbcTemplate jdbc, WikiImportApi wiki, MigrationCounters counters,
                                          MigrationIssueRecorder issues, MigrationJobRepository jobs,
                                          ObjectMapper json) {
        this.jdbc = jdbc;
        this.wiki = wiki;
        this.counters = counters;
        this.issues = issues;
        this.jobs = jobs;
        this.json = json;
    }

    public record Row(String metric, long source, long ledgerDone, long ledgerDeadLetter, long ledgerSkipped,
                      long wiki, long gap) {
    }

    public record Report(long jobId, String status, Instant generatedAt, List<Row> rows, long gapCount,
                         boolean explained, String error) {
    }

    /** 비동기로 시작한다(이미 도는 중이면 그대로). */
    public Report start(long jobId) {
        int changed = jdbc.update("""
                INSERT INTO migration_reconciliation (job_id, status, started_at) VALUES (?, 'RUNNING', now())
                ON CONFLICT (job_id) DO UPDATE SET status = 'RUNNING', started_at = now(), error = NULL
                 WHERE migration_reconciliation.status <> 'RUNNING'
                """, jobId);
        if (changed > 0) {
            executor.execute(() -> runSafely(jobId));
        }
        return latest(jobId).orElseThrow();
    }

    /** 지금 스레드에서 끝까지(테스트·도구). */
    public Report runNow(long jobId) {
        jdbc.update("""
                INSERT INTO migration_reconciliation (job_id, status, started_at) VALUES (?, 'RUNNING', now())
                ON CONFLICT (job_id) DO UPDATE SET status = 'RUNNING', started_at = now(), error = NULL
                """, jobId);
        compute(jobId);
        return latest(jobId).orElseThrow();
    }

    public java.util.Optional<Report> latest(long jobId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM migration_reconciliation WHERE job_id = ?",
                jobId);
        if (rows.isEmpty()) {
            return java.util.Optional.empty();
        }
        Map<String, Object> r = rows.get(0);
        List<Row> parsed = new ArrayList<>();
        String rowsJson = (String) r.get("rows_json");
        if (rowsJson != null) {
            try {
                for (var node : json.readTree(rowsJson)) {
                    parsed.add(new Row(node.path("metric").asText(), node.path("source").asLong(),
                            node.path("ledgerDone").asLong(), node.path("ledgerDeadLetter").asLong(),
                            node.path("ledgerSkipped").asLong(), node.path("wiki").asLong(), node.path("gap").asLong()));
                }
            } catch (Exception e) {
                // 형식을 못 읽으면 빈 표로 보인다(다시 계산하면 된다)
            }
        }
        Timestamp generated = (Timestamp) r.get("generated_at");
        return java.util.Optional.of(new Report(jobId, (String) r.get("status"),
                generated == null ? null : generated.toInstant(), parsed, ((Number) r.get("gap_count")).longValue(),
                Boolean.TRUE.equals(r.get("explained")), (String) r.get("error")));
    }

    private void runSafely(long jobId) {
        try {
            compute(jobId);
        } catch (RuntimeException e) {
            log.warn("대조 리포트 실패: job={}", jobId, e);
            jdbc.update("UPDATE migration_reconciliation SET status = 'FAILED', error = ? WHERE job_id = ?",
                    String.valueOf(e.getMessage()).substring(0, Math.min(250, String.valueOf(e.getMessage()).length())),
                    jobId);
        }
    }

    private void compute(long jobId) {
        MigrationJob job = jobs.findById(jobId).orElseThrow();
        MigrationCounters.Snapshot snapshot = counters.read(jobId);
        long actor = job.getRequestedBy();
        Set<Long> spaces = new LinkedHashSet<>();
        if (job.getTargetSpaceId() != null) {
            spaces.add(job.getTargetSpaceId());
        }
        spaces.addAll(jdbc.queryForList(
                "SELECT target_space_id FROM migration_space_mapping WHERE job_id = ? AND target_space_id IS NOT NULL",
                Long.class, jobId));
        boolean writes = job.getMode() == MigrationJobMode.IMPORT;
        String prefix = ImportKeys.family(job.getProvider()) + ":" + job.getSourceInstanceId() + ":";

        // -- 문서: 원장(object map, 대상 id 순) ⋈ 위키(imported-pages, 대상 id 순)
        long pageMatched = 0;
        long pageMissing = 0;
        long pageOrphans = 0;
        if (writes) {
            Iterator<long[]> ledger = keyset(after -> jdbc.query("""
                    SELECT target_page_id FROM migration_object_map
                     WHERE last_job_id = ? AND target_page_id IS NOT NULL AND target_page_id > ?
                     ORDER BY target_page_id LIMIT ?
                    """, (rs, n) -> new long[]{rs.getLong(1)}, jobId, after, PAGE));
            Iterator<WikiImportApi.ImportedPageRow> wikiRows = mergedPages(actor, spaces);
            long[] l = next(ledger);
            WikiImportApi.ImportedPageRow w = next(wikiRows);
            while (l != null || w != null) {
                if (w == null || (l != null && l[0] < w.pageId())) {
                    pageMissing++;
                    issues.record(jobId, null, MigrationIssueSeverity.ERROR, GAP, "page-target:" + l[0]);
                    l = next(ledger);
                } else if (l == null || w.pageId() < l[0]) {
                    if (w.importKey() != null && w.importKey().startsWith(prefix)) {
                        pageOrphans++;
                        issues.record(jobId, null, MigrationIssueSeverity.WARNING, ORPHAN, "page-target:" + w.pageId());
                    }
                    w = next(wikiRows);
                } else {
                    pageMatched++;
                    l = next(ledger);
                    w = next(wikiRows);
                }
            }
        }

        // -- 첨부: 원장(blob, 위키 첨부 id 순) ⋈ 위키(imported-attachments, 첨부 id 순) — 크기·sha256까지
        long blobMatched = 0;
        long blobMissing = 0;
        long bytesMatched = 0;
        if (writes) {
            Iterator<Object[]> ledger = keyset(after -> jdbc.query("""
                    SELECT target_attachment_id, transferred_bytes, actual_sha256, filename FROM migration_blob
                     WHERE job_id = ? AND target_attachment_id IS NOT NULL AND target_attachment_id > ?
                     ORDER BY target_attachment_id LIMIT ?
                    """, (rs, n) -> new Object[]{rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4)},
                    jobId, after, PAGE), row -> (Long) row[0]);
            Iterator<WikiImportApi.ImportedAttachmentRow> wikiRows = mergedAttachments(actor, spaces);
            Object[] l = next(ledger);
            WikiImportApi.ImportedAttachmentRow w = next(wikiRows);
            while (l != null) {
                long id = (Long) l[0];
                while (w != null && w.attachmentId() < id) {
                    w = next(wikiRows);
                }
                if (w != null && w.attachmentId() == id) {
                    boolean same = w.sizeBytes() == (Long) l[1]
                            && (l[2] == null || w.sha256() == null || w.sha256().equalsIgnoreCase((String) l[2]));
                    if (same) {
                        blobMatched++;
                        bytesMatched += w.sizeBytes();
                    } else {
                        blobMissing++;
                        issues.record(jobId, null, MigrationIssueSeverity.ERROR, GAP, "attachment:" + l[3] + "#" + id);
                    }
                    w = next(wikiRows);
                } else {
                    blobMissing++;
                    issues.record(jobId, null, MigrationIssueSeverity.ERROR, GAP, "attachment:" + l[3] + "#" + id);
                }
                l = next(ledger);
            }
        }

        long pagesSource = snapshot.total("PAGE");
        long pageDone = snapshot.count("PAGE", MigrationItemStatus.COMPLETED);
        long pageDead = snapshot.count("PAGE", MigrationItemStatus.DEAD_LETTER);
        long pageSkipped = snapshot.count("PAGE", MigrationItemStatus.SKIPPED);
        long blobSource = snapshot.total("BLOB");
        long blobDone = snapshot.count("BLOB", MigrationItemStatus.COMPLETED);
        long blobDead = snapshot.count("BLOB", MigrationItemStatus.DEAD_LETTER);
        long blobSkipped = snapshot.count("BLOB", MigrationItemStatus.SKIPPED);
        long bytesSource = snapshot.bytes("BLOB", null);
        long bytesDone = snapshot.bytes("BLOB", MigrationItemStatus.COMPLETED);

        List<Row> rows = List.of(
                new Row("PAGES", pagesSource, pageDone, pageDead, pageSkipped, writes ? pageMatched : pageDone,
                        writes ? pageMissing : 0),
                new Row("ATTACHMENTS", blobSource, blobDone, blobDead, blobSkipped, writes ? blobMatched : blobDone,
                        writes ? blobMissing : 0),
                new Row("BYTES", bytesSource, bytesDone, 0, 0, writes ? bytesMatched : bytesDone,
                        writes ? Math.max(0, bytesDone - bytesMatched) : 0));
        long gapCount = (writes ? pageMissing + blobMissing : 0);
        // 설명된다 = 위키와 어긋난 것이 없고, 원본 인벤토리가 원장 결말(완료·데드레터·건너뜀)로 전부 갈렸다.
        boolean explained = gapCount == 0
                && pagesSource == pageDone + pageDead + pageSkipped
                && blobSource == blobDone + blobDead + blobSkipped;
        ArrayNode array = json.createArrayNode();
        for (Row row : rows) {
            ObjectNode node = array.addObject();
            node.put("metric", row.metric());
            node.put("source", row.source());
            node.put("ledgerDone", row.ledgerDone());
            node.put("ledgerDeadLetter", row.ledgerDeadLetter());
            node.put("ledgerSkipped", row.ledgerSkipped());
            node.put("wiki", row.wiki());
            node.put("gap", row.gap());
        }
        jdbc.update("""
                UPDATE migration_reconciliation SET status = 'READY', rows_json = ?, gap_count = ?, explained = ?,
                       generated_at = now(), error = NULL
                 WHERE job_id = ?
                """, array.toString(), gapCount, explained, jobId);
        log.info("대조 리포트: job={} 문서 일치 {} 유실 {} 고아 {} · 첨부 일치 {} 불일치 {}", jobId, pageMatched, pageMissing,
                pageOrphans, blobMatched, blobMissing);
    }

    /** CSV(UTF-8, 헤더 한 줄). */
    public String csv(Report report) {
        StringBuilder out = new StringBuilder("metric,source,ledgerDone,ledgerDeadLetter,ledgerSkipped,wiki,gap\n");
        for (Row row : report.rows()) {
            out.append(row.metric()).append(',').append(row.source()).append(',').append(row.ledgerDone()).append(',')
                    .append(row.ledgerDeadLetter()).append(',').append(row.ledgerSkipped()).append(',')
                    .append(row.wiki()).append(',').append(row.gap()).append('\n');
        }
        return out.toString();
    }

    // -- 키셋 순회 ------------------------------------------------------------

    private Iterator<WikiImportApi.ImportedPageRow> mergedPages(long actor, Set<Long> spaces) {
        List<Iterator<WikiImportApi.ImportedPageRow>> sources = new ArrayList<>();
        for (Long space : spaces) {
            sources.add(cursor(after -> wiki.importedPages(actor, space, after, PAGE)));
        }
        return merge(sources, WikiImportApi.ImportedPageRow::pageId);
    }

    private Iterator<WikiImportApi.ImportedAttachmentRow> mergedAttachments(long actor, Set<Long> spaces) {
        List<Iterator<WikiImportApi.ImportedAttachmentRow>> sources = new ArrayList<>();
        for (Long space : spaces) {
            sources.add(cursor(after -> wiki.importedAttachments(actor, space, after, PAGE)));
        }
        return merge(sources, WikiImportApi.ImportedAttachmentRow::attachmentId);
    }

    /** 위키 키셋 한 줄기(nextAfter로 잇는다). */
    private static <T> Iterator<T> cursor(LongFunction<WikiImportApi.KeysetPage<T>> fetch) {
        return new Iterator<>() {
            private Iterator<T> page = List.<T>of().iterator();
            private Long after = 0L;

            @Override
            public boolean hasNext() {
                while (!page.hasNext() && after != null) {
                    WikiImportApi.KeysetPage<T> next = fetch.apply(after);
                    page = next.rows().iterator();
                    after = next.nextAfter();
                }
                return page.hasNext();
            }

            @Override
            public T next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                return page.next();
            }
        };
    }

    /** 각자 정렬된 줄기들을 하나로(k-way). */
    private static <T> Iterator<T> merge(List<Iterator<T>> sources, java.util.function.ToLongFunction<T> key) {
        PriorityQueue<Object[]> heap = new PriorityQueue<>((a, b) -> Long.compare(
                key.applyAsLong(cast(a[0])), key.applyAsLong(cast(b[0]))));
        for (Iterator<T> source : sources) {
            if (source.hasNext()) {
                heap.add(new Object[]{source.next(), source});
            }
        }
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                return !heap.isEmpty();
            }

            @Override
            @SuppressWarnings("unchecked")
            public T next() {
                Object[] top = heap.poll();
                if (top == null) {
                    throw new NoSuchElementException();
                }
                Iterator<T> source = (Iterator<T>) top[1];
                if (source.hasNext()) {
                    heap.add(new Object[]{source.next(), source});
                }
                return (T) top[0];
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static <T> T cast(Object value) {
        return (T) value;
    }

    /** 원장 키셋(첫 열이 키). */
    private static Iterator<long[]> keyset(LongFunction<List<long[]>> fetch) {
        return keyset(fetch, row -> row[0]);
    }

    private static <R> Iterator<R> keyset(LongFunction<List<R>> fetch, java.util.function.ToLongFunction<R> key) {
        return new Iterator<>() {
            private Iterator<R> page = List.<R>of().iterator();
            private long after = 0;
            private boolean done;

            @Override
            public boolean hasNext() {
                while (!page.hasNext() && !done) {
                    List<R> rows = fetch.apply(after);
                    if (rows.size() < PAGE) {
                        done = true;
                    }
                    if (!rows.isEmpty()) {
                        after = key.applyAsLong(rows.get(rows.size() - 1));
                    }
                    page = rows.iterator();
                }
                return page.hasNext();
            }

            @Override
            public R next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                return page.next();
            }
        };
    }

    private static <T> T next(Iterator<T> iterator) {
        return iterator.hasNext() ? iterator.next() : null;
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
