package com.platform.migrationservice.migration.ledger;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 처리 중인 점유의 lease를 lease/3마다 연장한다(감사 S-30). 수 GB 첨부를 옮기는 동안 lease가 만료돼
 * 다른 노드가 같은 일을 두 번 하는 것을 막는다.
 *
 * <p>연장이 0행이면(다른 노드가 회수했거나 잡이 끝났다) 그 작업 스레드를 interrupt하고
 * {@link Lease#isLost()}를 세운다 — 작업은 즉시 멈춰야 하고, 결과를 내더라도 펜싱이 버린다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class LeaseHeartbeat {

    private final MigrationLedger ledger;
    private final Map<MigrationLedger.LeaseKey, Lease> held = new ConcurrentHashMap<>();

    public Lease hold(String table, long jobId, long id, String claimToken) {
        MigrationLedger.requireLedgerTable(table);
        Lease lease = new Lease(table, new MigrationLedger.LeaseKey(jobId, id, claimToken), Thread.currentThread());
        held.put(lease.key(), lease);
        return lease;
    }

    /**
     * 배치로 집었지만 아직 차례가 오지 않은 항목의 점유(Codex 64 #4). 앞 항목이 큰 첨부로 몇 분을 쓰는 동안에도 이
     * 점유가 연장돼 다른 노드가 회수하지 않는다. 잃어도 스레드를 깨우지 않는다(지금 도는 건 다른 항목이다) —
     * 차례가 왔을 때 {@link Lease#isLost()}를 보고 건너뛴다.
     */
    public Lease holdQueued(String table, long jobId, long id, String claimToken) {
        MigrationLedger.requireLedgerTable(table);
        Lease lease = new Lease(table, new MigrationLedger.LeaseKey(jobId, id, claimToken), null);
        held.put(lease.key(), lease);
        return lease;
    }

    public int heldCount() {
        return held.size();
    }

    /** 한 번 돈다. 잃은 점유 수를 돌려준다. */
    public int beat(Instant leaseUntil) {
        int lost = 0;
        for (String table : List.of("migration_item", "migration_blob")) {
            List<MigrationLedger.LeaseKey> keys = new ArrayList<>();
            for (Lease lease : held.values()) {
                if (lease.table().equals(table)) {
                    keys.add(lease.key());
                }
            }
            if (keys.isEmpty()) {
                continue;
            }
            Set<MigrationLedger.LeaseKey> kept = new HashSet<>(ledger.extendLeases(table, keys, leaseUntil));
            for (MigrationLedger.LeaseKey key : keys) {
                if (!kept.contains(key)) {
                    Lease lease = held.remove(key);
                    if (lease != null && lease.markLost()) {
                        lost++;
                        log.warn("lease를 잃었다 — 작업을 멈춘다: table={} job={} id={}", table, key.jobId(), key.id());
                    }
                }
            }
        }
        return lost;
    }

    /** 점유 하나. try-with-resources로 해제한다. */
    public final class Lease implements AutoCloseable {
        private final String table;
        private final MigrationLedger.LeaseKey key;
        private final Thread owner;
        private volatile boolean lost;
        private volatile boolean closed;

        private Lease(String table, MigrationLedger.LeaseKey key, Thread owner) {
            this.table = table;
            this.key = key;
            this.owner = owner;
        }

        String table() {
            return table;
        }

        MigrationLedger.LeaseKey key() {
            return key;
        }

        public boolean isLost() {
            return lost;
        }

        private synchronized boolean markLost() {
            if (closed || lost) {
                return false;
            }
            lost = true;
            if (owner != null) {
                owner.interrupt();
            }
            return true;
        }

        @Override
        public synchronized void close() {
            closed = true;
            held.remove(key, this);
            if (lost && owner != null) {
                // 작업 스레드에 남은 interrupt 표시를 지운다 — 같은 스레드가 다음 항목을 이어 받는다.
                Thread.interrupted();
            }
        }
    }
}
