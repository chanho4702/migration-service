package com.platform.migrationservice.migration;

import com.platform.common.error.ConflictException;
import com.platform.common.error.NotFoundException;
import com.platform.migrationservice.migration.discovery.DiscoveredBlob;
import com.platform.migrationservice.migration.discovery.DiscoveredItem;
import com.platform.migrationservice.migration.dto.MigrationItemEnqueueRequest;
import com.platform.migrationservice.migration.model.MigrationItem;
import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobStatus;
import com.platform.migrationservice.migration.repository.MigrationItemRepository;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.util.List;

/**
 * 원장 삽입. 발견은 배치 upsert(감사 S-15 — 1,000건을 한 문장으로, 잡 행 잠금 없이), 관리 API의 단건
 * 등록은 예전처럼 엔티티 저장이다.
 */
@Component
@RequiredArgsConstructor
public class MigrationItemIntake {

    private final MigrationJobRepository jobs;
    private final MigrationItemRepository items;
    private final JdbcTemplate jdbc;
    private final com.platform.migrationservice.migration.ledger.MigrationIssueRecorder issues;

    /** 델타: 원본에서 부모가 바뀐 문서 — 원장은 맞췄지만 위키의 위치는 아직 옮기지 못한다(이동 계약 대기). */
    public static final String PAGE_MOVED = "DELTA_PAGE_MOVED_NOT_APPLIED";

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public MigrationItem insert(long jobId, MigrationItemEnqueueRequest req) {
        MigrationJob job = jobs.findByIdForUpdate(jobId)
                .orElseThrow(() -> new NotFoundException("마이그레이션 작업을 찾을 수 없습니다: " + jobId));
        if (job.getStatus() != MigrationJobStatus.PENDING) {
            throw new ConflictException("이미 시작된 job에는 원본을 추가할 수 없습니다: " + job.getStatus());
        }
        return items.saveAndFlush(MigrationItem.pending(jobId, req.externalObjectId(),
                req.sourceVersion(), req.sourceChecksum(), req.payloadRef(), req.siblingOrder()));
    }

    /**
     * 발견 배치를 한 문장으로 넣는다. 이미 있는 항목은 형제 순서·부모만 갱신한다(본문·버전은 건드리지
     * 않는다 — 진행 중인 처리 순서에 영향이 없다). 잡이 PENDING이 아니면 아무것도 넣지 않는다.
     *
     * <p>호출자의 트랜잭션에서 돈다(커서 갱신과 같은 트랜잭션이어야 재개가 정확하다).
     *
     * @return 새로 담긴 수
     */
    public int upsertBatch(long jobId, List<DiscoveredItem> batch) {
        if (batch.isEmpty()) {
            return 0;
        }
        int n = batch.size();
        String[] external = new String[n];
        String[] keys = new String[n];
        String[] versions = new String[n];
        String[] checksums = new String[n];
        String[] refs = new String[n];
        String[] parents = new String[n];
        Integer[] orders = new Integer[n];
        for (int i = 0; i < n; i++) {
            DiscoveredItem item = batch.get(i);
            // 엔티티 팩토리로 검증(길이·체크섬 형식)과 source_key 계산을 한 곳에서 한다.
            MigrationItem probe = MigrationItem.pending(jobId, item.externalObjectId(), item.sourceVersion(),
                    item.sourceChecksum(), item.payloadRef(), item.siblingOrder());
            external[i] = probe.getExternalObjectId();
            keys[i] = probe.getSourceKey();
            versions[i] = probe.getSourceVersion();
            checksums[i] = probe.getSourceChecksum();
            refs[i] = probe.getPayloadRef();
            parents[i] = item.parentExternalId() == null || item.parentExternalId().isBlank()
                    ? null : truncate(item.parentExternalId(), 512);
            orders[i] = item.siblingOrder();
        }
        Integer inserted = jdbc.execute((java.sql.Connection con) -> {
            try (var ps = con.prepareStatement("""
                    WITH ins AS (
                        INSERT INTO migration_item AS m (job_id, source_key, external_object_id, source_version,
                                                         source_checksum, payload_ref, parent_external_id,
                                                         sibling_order, stage, status, lane)
                        SELECT ?, d.k, d.e, d.v, d.c, d.r, d.p, d.o, 'EXTRACT', 'PENDING', 'META'
                          FROM unnest(?::text[], ?::text[], ?::text[], ?::text[], ?::text[], ?::text[], ?::int[])
                               AS d(k, e, v, c, r, p, o)
                         WHERE EXISTS (SELECT 1 FROM migration_job j WHERE j.id = ? AND j.status = 'PENDING')
                        ON CONFLICT (job_id, source_key) DO UPDATE
                           SET sibling_order = COALESCE(EXCLUDED.sibling_order, m.sibling_order),
                               parent_external_id = COALESCE(EXCLUDED.parent_external_id, m.parent_external_id),
                               updated_at = now(), lock_version = m.lock_version + 1
                         WHERE (EXCLUDED.sibling_order IS NOT NULL
                                AND m.sibling_order IS DISTINCT FROM EXCLUDED.sibling_order)
                            OR (EXCLUDED.parent_external_id IS NOT NULL
                                AND m.parent_external_id IS DISTINCT FROM EXCLUDED.parent_external_id)
                        RETURNING (m.lock_version = 0) AS inserted)
                    SELECT count(*) FILTER (WHERE inserted) FROM ins
                    """)) {
                ps.setLong(1, jobId);
                ps.setArray(2, array(con, "text", keys));
                ps.setArray(3, array(con, "text", external));
                ps.setArray(4, array(con, "text", versions));
                ps.setArray(5, array(con, "text", checksums));
                ps.setArray(6, array(con, "text", refs));
                ps.setArray(7, array(con, "text", parents));
                ps.setArray(8, array(con, "int", orders));
                ps.setLong(9, jobId);
                try (var rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }
        });
        return inserted == null ? 0 : inserted;
    }

    /**
     * 델타 실행의 배치(W6). 이번 실행에서 봤다는 표시(last_seen_run)를 남기고, 원본 상태 지문이 바뀐 항목은 처음
     * 단계로 되돌린다(끝난·건너뛴·데드레터 항목만 — 처리 중인 것은 건드리지 않는다). 새 문서는 새 항목. 변경 판정이
     * 발견 시점에 끝나므로 바뀌지 않은 문서는 원본 호출(EXTRACT)도 위키 쓰기도 다시 하지 않는다(S-46).
     *
     * @return 새로 담겼거나 다시 돌릴 항목 수
     */
    public int upsertDelta(long jobId, long runId, List<DiscoveredItem> batch) {
        if (batch.isEmpty()) {
            return 0;
        }
        int n = batch.size();
        String[] external = new String[n];
        String[] keys = new String[n];
        String[] versions = new String[n];
        String[] checksums = new String[n];
        String[] refs = new String[n];
        String[] parents = new String[n];
        Integer[] orders = new Integer[n];
        for (int i = 0; i < n; i++) {
            DiscoveredItem item = batch.get(i);
            MigrationItem probe = MigrationItem.pending(jobId, item.externalObjectId(), item.sourceVersion(),
                    item.sourceChecksum(), item.payloadRef(), item.siblingOrder());
            external[i] = probe.getExternalObjectId();
            keys[i] = probe.getSourceKey();
            versions[i] = probe.getSourceVersion();
            checksums[i] = probe.getSourceChecksum();
            refs[i] = probe.getPayloadRef();
            parents[i] = item.parentExternalId() == null || item.parentExternalId().isBlank()
                    ? null : truncate(item.parentExternalId(), 512);
            orders[i] = item.siblingOrder();
        }
        Integer touched = jdbc.execute((java.sql.Connection con) -> {
            // 원본에서 부모가 바뀐 끝난 문서(이동) — 위키 import API에는 아직 이동 계약이 없어 위치를 옮기지 못한다.
            // 원장의 부모는 맞춰 두고(루트로 옮긴 것도 NULL로) 보고서에 남긴다(Codex 72 #9).
            List<Object[]> moved = new java.util.ArrayList<>();
            try (var ps = con.prepareStatement("""
                    SELECT m.id, m.external_object_id FROM migration_item m
                      JOIN unnest(?::text[], ?::text[]) AS d(k, p) ON m.source_key = d.k
                     WHERE m.job_id = ? AND m.status IN ('COMPLETED', 'SKIPPED', 'DEAD_LETTER')
                       AND m.parent_external_id IS DISTINCT FROM d.p
                    """)) {
                ps.setArray(1, array(con, "text", keys));
                ps.setArray(2, array(con, "text", parents));
                ps.setLong(3, jobId);
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) {
                        moved.add(new Object[]{rs.getLong(1), rs.getString(2)});
                    }
                }
            }
            int changed;
            // 다시 돌릴 것: 본문 지문이 바뀌었거나 형제 순서가 바뀐 것(순서는 RESOLVE의 unchanged 경로가 resequence로
            // 맞춘다). 부모·순서·위치(payload_ref — 바꿔 끼운 내보내기의 새 zip 좌표, #5)는 NULL까지 그대로 덮는다.
            try (var ps = con.prepareStatement("""
                    UPDATE migration_item m
                       SET stage = CASE WHEN m.source_checksum <> d.c OR (d.o IS NOT NULL
                                             AND m.sibling_order IS DISTINCT FROM d.o) THEN 'EXTRACT' ELSE m.stage END,
                           lane = CASE WHEN m.source_checksum <> d.c OR (d.o IS NOT NULL
                                            AND m.sibling_order IS DISTINCT FROM d.o) THEN 'META' ELSE m.lane END,
                           status = CASE WHEN m.source_checksum <> d.c OR (d.o IS NOT NULL
                                             AND m.sibling_order IS DISTINCT FROM d.o) THEN 'PENDING' ELSE m.status END,
                           ready_at = CASE WHEN m.source_checksum <> d.c OR (d.o IS NOT NULL
                                             AND m.sibling_order IS DISTINCT FROM d.o) THEN 'epoch' ELSE m.ready_at END,
                           retry_count = CASE WHEN m.source_checksum <> d.c OR (d.o IS NOT NULL
                                             AND m.sibling_order IS DISTINCT FROM d.o) THEN 0 ELSE m.retry_count END,
                           dead_lettered_at = CASE WHEN m.source_checksum <> d.c OR (d.o IS NOT NULL
                                             AND m.sibling_order IS DISTINCT FROM d.o) THEN NULL ELSE m.dead_lettered_at END,
                           skip_reason = CASE WHEN m.source_checksum <> d.c OR (d.o IS NOT NULL
                                             AND m.sibling_order IS DISTINCT FROM d.o) THEN NULL ELSE m.skip_reason END,
                           deferred_since = CASE WHEN m.source_checksum <> d.c OR (d.o IS NOT NULL
                                             AND m.sibling_order IS DISTINCT FROM d.o) THEN NULL ELSE m.deferred_since END,
                           source_version = d.v, source_checksum = d.c, payload_ref = d.r,
                           parent_external_id = d.p, sibling_order = COALESCE(d.o, m.sibling_order),
                           last_seen_run = ?, missing_streak = 0,
                           updated_at = now(), lock_version = m.lock_version + 1
                      FROM unnest(?::text[], ?::text[], ?::text[], ?::text[], ?::text[], ?::int[]) AS d(k, v, c, r, p, o)
                     WHERE m.job_id = ? AND m.source_key = d.k
                       AND m.status IN ('COMPLETED', 'SKIPPED', 'DEAD_LETTER')
                       AND (m.source_checksum <> d.c
                            OR (d.o IS NOT NULL AND m.sibling_order IS DISTINCT FROM d.o)
                            OR m.parent_external_id IS DISTINCT FROM d.p
                            OR m.payload_ref IS DISTINCT FROM d.r)
                    RETURNING m.status = 'PENDING'
                    """)) {
                ps.setLong(1, runId);
                ps.setArray(2, array(con, "text", keys));
                ps.setArray(3, array(con, "text", versions));
                ps.setArray(4, array(con, "text", checksums));
                ps.setArray(5, array(con, "text", refs));
                ps.setArray(6, array(con, "text", parents));
                ps.setArray(7, array(con, "int", orders));
                ps.setLong(8, jobId);
                changed = 0;
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) {
                        if (rs.getBoolean(1)) {
                            changed++;
                        }
                    }
                }
            }
            for (Object[] row : moved) {
                issues.record(jobId, (Long) row[0], com.platform.migrationservice.migration.model.MigrationIssueSeverity.WARNING,
                        PAGE_MOVED, "page:" + row[1]);
            }
            int inserted;
            try (var ps = con.prepareStatement("""
                    WITH ins AS (
                        INSERT INTO migration_item AS m (job_id, source_key, external_object_id, source_version,
                                                         source_checksum, payload_ref, parent_external_id, stage,
                                                         status, lane, last_seen_run)
                        SELECT ?, d.k, d.e, d.v, d.c, d.r, d.p, 'EXTRACT', 'PENDING', 'META', ?
                          FROM unnest(?::text[], ?::text[], ?::text[], ?::text[], ?::text[], ?::text[])
                               AS d(k, e, v, c, r, p)
                         WHERE EXISTS (SELECT 1 FROM migration_job j WHERE j.id = ? AND j.status = 'RUNNING')
                        ON CONFLICT (job_id, source_key) DO UPDATE
                           SET last_seen_run = EXCLUDED.last_seen_run, missing_streak = 0,
                               parent_external_id = COALESCE(EXCLUDED.parent_external_id, m.parent_external_id)
                        RETURNING (m.lock_version = 0) AS inserted)
                    SELECT count(*) FILTER (WHERE inserted) FROM ins
                    """)) {
                ps.setLong(1, jobId);
                ps.setLong(2, runId);
                ps.setArray(3, array(con, "text", keys));
                ps.setArray(4, array(con, "text", external));
                ps.setArray(5, array(con, "text", versions));
                ps.setArray(6, array(con, "text", checksums));
                ps.setArray(7, array(con, "text", refs));
                ps.setArray(8, array(con, "text", parents));
                ps.setLong(9, jobId);
                try (var rs = ps.executeQuery()) {
                    rs.next();
                    inserted = rs.getInt(1);
                }
            }
            return changed + inserted;
        });
        return touched == null ? 0 : touched;
    }

    /**
     * 원본이 알려 준 첨부 식별(버전·sha256·크기)이 원장과 다르다 — 알려 준 값만 견준다(원본이 크기를 안 주면 비교하지
     * 않는다: 스테이징이 실측 크기를 채워 두므로 null과 견주면 매번 바뀐 것으로 보인다). 처리 중(RUNNING)인 행은
     * 건드리지 않는다 — 다음 델타가 다시 본다.
     */
    private static final String BLOB_CHANGED = """
            (b.status <> 'RUNNING' AND (
                (EXCLUDED.source_version IS NOT NULL AND EXCLUDED.source_version IS DISTINCT FROM b.source_version)
             OR (EXCLUDED.declared_sha256 IS NOT NULL AND EXCLUDED.declared_sha256 IS DISTINCT FROM b.declared_sha256)
             OR (EXCLUDED.declared_size IS NOT NULL AND EXCLUDED.declared_size IS DISTINCT FROM b.declared_size)))""";

    /**
     * 첨부 배치(W2 원장). 소속 문서 항목을 source_key로 찾아 붙인다. 이미 있으면 위치·크기만 갱신한다.
     *
     * @return 소속 문서가 없어 건너뛴 수
     */
    public int upsertBlobs(long jobId, List<DiscoveredBlob> blobs) {
        if (blobs.isEmpty()) {
            return 0;
        }
        int n = blobs.size();
        String[] pageKeys = new String[n];
        String[] keys = new String[n];
        String[] locators = new String[n];
        String[] names = new String[n];
        String[] types = new String[n];
        Long[] sizes = new Long[n];
        String[] shas = new String[n];
        String[] versions = new String[n];
        for (int i = 0; i < n; i++) {
            DiscoveredBlob blob = blobs.get(i);
            pageKeys[i] = MigrationItem.sourceKeyFor(blob.pageExternalId());
            keys[i] = MigrationItem.sourceKeyFor(require(blob.blobKey(), "blobKey"));
            locators[i] = require(blob.locatorJson(), "locatorJson");
            names[i] = truncate(require(blob.filename(), "filename"), 1024);
            types[i] = blob.mediaType() == null ? null : truncate(blob.mediaType(), 255);
            sizes[i] = blob.declaredSize();
            shas[i] = blob.declaredSha256();
            versions[i] = blob.sourceVersion() == null ? null : truncate(blob.sourceVersion(), 100);
        }
        Integer attached = jdbc.execute((java.sql.Connection con) -> {
            try (var ps = con.prepareStatement("""
                    WITH d AS (
                        SELECT * FROM unnest(?::text[], ?::text[], ?::text[], ?::text[], ?::text[], ?::bigint[],
                                             ?::text[], ?::text[]) AS d(pk, k, loc, name, mt, sz, sha, ver)),
                    ins AS (
                        INSERT INTO migration_blob AS b (job_id, item_id, source_key, source_locator, filename,
                                                         media_type, declared_size, declared_sha256, source_version,
                                                         stage, status)
                        SELECT ?, i.id, d.k, d.loc, d.name, d.mt, d.sz, d.sha, d.ver, 'TRANSFER', 'PENDING'
                          FROM d JOIN migration_item i ON i.job_id = ? AND i.source_key = d.pk
                        ON CONFLICT (job_id, source_key) DO UPDATE
                           SET source_locator = EXCLUDED.source_locator, filename = EXCLUDED.filename,
                               media_type = EXCLUDED.media_type,
                               declared_size = COALESCE(EXCLUDED.declared_size, b.declared_size),
                               declared_sha256 = COALESCE(EXCLUDED.declared_sha256, b.declared_sha256),
                               source_version = COALESCE(EXCLUDED.source_version, b.source_version),
                               -- 같은 키의 원본 바이트가 바뀌었으면(60 P1 — 노션 파일 블록처럼 키가 안정적인 공급자)
                               -- 끝난·실패한 행도 처음부터 다시 옮긴다. 지문을 비워 옛 스풀·결과를 쓰지 않게 한다.
                               status = CASE WHEN %1$s THEN 'PENDING' ELSE b.status END,
                               stage = CASE WHEN %1$s THEN 'TRANSFER' ELSE b.stage END,
                               actual_sha256 = CASE WHEN %1$s THEN NULL ELSE b.actual_sha256 END,
                               staged_size = CASE WHEN %1$s THEN NULL ELSE b.staged_size END,
                               transferred_bytes = CASE WHEN %1$s THEN 0 ELSE b.transferred_bytes END,
                               upload_session_id = CASE WHEN %1$s THEN NULL ELSE b.upload_session_id END,
                               target_outcome = CASE WHEN %1$s THEN NULL ELSE b.target_outcome END,
                               retry_count = CASE WHEN %1$s THEN 0 ELSE b.retry_count END,
                               session_attempts = CASE WHEN %1$s THEN 0 ELSE b.session_attempts END,
                               dead_lettered_at = CASE WHEN %1$s THEN NULL ELSE b.dead_lettered_at END,
                               last_error_code = CASE WHEN %1$s THEN NULL ELSE b.last_error_code END,
                               skip_reason = CASE WHEN %1$s THEN NULL ELSE b.skip_reason END,
                               ready_at = CASE WHEN %1$s THEN 'epoch'::timestamptz ELSE b.ready_at END,
                               updated_at = now(), lock_version = b.lock_version + 1
                         WHERE b.status NOT IN ('COMPLETED', 'RUNNING') OR %1$s
                        RETURNING 1)
                    SELECT count(*) FROM d JOIN migration_item i ON i.job_id = ? AND i.source_key = d.pk
                    """.formatted(BLOB_CHANGED))) {
                ps.setArray(1, array(con, "text", pageKeys));
                ps.setArray(2, array(con, "text", keys));
                ps.setArray(3, array(con, "text", locators));
                ps.setArray(4, array(con, "text", names));
                ps.setArray(5, array(con, "text", types));
                ps.setArray(6, array(con, "bigint", sizes));
                ps.setArray(7, array(con, "text", shas));
                ps.setArray(8, array(con, "text", versions));
                ps.setLong(9, jobId);
                ps.setLong(10, jobId);
                ps.setLong(11, jobId);
                try (var rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }
        });
        return n - (attached == null ? 0 : attached);
    }

    /**
     * 이미 담긴 항목의 원본 형제 순서만 다시 적는다(M2).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean updateSiblingOrder(long itemId, Integer siblingOrder) {
        MigrationItem item = items.findById(itemId).orElse(null);
        if (item == null || !item.applySiblingOrder(siblingOrder)) {
            return false;
        }
        items.saveAndFlush(item);
        return true;
    }

    private static Array array(java.sql.Connection con, String type, Object[] values) throws java.sql.SQLException {
        return con.createArrayOf(type, values);
    }

    private static String require(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
