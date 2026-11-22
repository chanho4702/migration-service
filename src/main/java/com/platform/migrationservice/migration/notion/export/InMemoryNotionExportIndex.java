package com.platform.migrationservice.migration.notion.export;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;

/**
 * 힙 색인. 경로 문자열 대신 128비트 해시(SHA-256 앞 16바이트)를 키로, 값은 long 배열 슬롯에 담는다.
 *
 * <p>객체를 엔트리마다 만들지 않으므로 GC 압력이 없고 크기가 예측된다: 페이지 슬롯 10 long,
 * 첨부 슬롯 6 long, 적재율 0.6 이하. 128비트 해시 충돌 확률은 수천만 엔트리에서도 무시할 수 있다.
 * 단일 스레드 발견 단계 전용이다(동시 쓰기 없음) — 조회는 발견이 끝난 뒤 여러 스레드가 해도 된다.</p>
 */
public final class InMemoryNotionExportIndex implements NotionExportIndex {

    private static final int PAGE_STRIDE = 10;   // k1 k2 | off csize size meta | idH idL | parH parL
    private static final int ASSET_STRIDE = 6;   // k1 k2 | off csize size meta
    private static final long FLAG_SYNTHETIC = 1L << 32;
    private static final long FLAG_SITEMAP = 1L << 33;

    private final Table pages = new Table(PAGE_STRIDE);
    private final Table assets = new Table(ASSET_STRIDE);

    @Override
    public boolean putPage(String path, String pageId, boolean syntheticId, ZipEntryLocator locator) {
        long[] key = key(path);
        int slot = pages.insert(key[0], key[1]);
        if (slot < 0) {
            return false;
        }
        long[] id = NotionExportIds.toLongs(pageId);
        long[] data = pages.data;
        writeLocator(data, slot, locator, syntheticId ? FLAG_SYNTHETIC : 0);
        data[slot + 6] = id[0];
        data[slot + 7] = id[1];
        return true;
    }

    @Override
    public boolean putAsset(String path, ZipEntryLocator locator) {
        long[] key = key(path);
        int slot = assets.insert(key[0], key[1]);
        if (slot < 0) {
            return false;
        }
        writeLocator(assets.data, slot, locator, 0);
        return true;
    }

    @Override
    public Optional<PageEntry> page(String path) {
        long[] key = key(path);
        int slot = pages.find(key[0], key[1]);
        if (slot < 0) {
            return Optional.empty();
        }
        long[] data = pages.data;
        long meta = data[slot + 5];
        String parent = (meta & FLAG_SITEMAP) != 0 ? NotionExportIds.fromLongs(data[slot + 8], data[slot + 9]) : null;
        return Optional.of(new PageEntry(NotionExportIds.fromLongs(data[slot + 6], data[slot + 7]),
                (meta & FLAG_SYNTHETIC) != 0, readLocator(data, slot), parent));
    }

    @Override
    public Optional<ZipEntryLocator> asset(String path) {
        long[] key = key(path);
        int slot = assets.find(key[0], key[1]);
        return slot < 0 ? Optional.empty() : Optional.of(readLocator(assets.data, slot));
    }

    @Override
    public void setSitemapParent(String childPath, String parentPageId) {
        long[] key = key(childPath);
        int slot = pages.find(key[0], key[1]);
        if (slot < 0) {
            return;
        }
        long[] parent = NotionExportIds.toLongs(parentPageId);
        long[] data = pages.data;
        data[slot + 5] |= FLAG_SITEMAP;
        data[slot + 8] = parent[0];
        data[slot + 9] = parent[1];
    }

    @Override
    public long pageCount() {
        return pages.size;
    }

    @Override
    public long assetCount() {
        return assets.size;
    }

    /** 현재 테이블이 잡고 있는 long 배열 바이트 — 힙 상한 테스트·메트릭용. */
    public long retainedBytes() {
        return (long) pages.data.length * Long.BYTES + (long) assets.data.length * Long.BYTES;
    }

    private static void writeLocator(long[] data, int slot, ZipEntryLocator locator, long flags) {
        if (locator.part() > 0xFFFF || locator.method() > 0xFF) {
            throw new IllegalArgumentException("part or method out of range");
        }
        data[slot + 2] = locator.localHeaderOffset();
        data[slot + 3] = locator.compressedSize();
        data[slot + 4] = locator.size();
        // meta 비트: crc 0-31 | 플래그 32-33 | method 34-41 | part 42-57
        data[slot + 5] = (locator.crc32() & 0xFFFFFFFFL) | flags
                | ((long) (locator.method() & 0xFF)) << 34
                | ((long) (locator.part() & 0xFFFF)) << 42;
    }

    private static ZipEntryLocator readLocator(long[] data, int slot) {
        long meta = data[slot + 5];
        int part = (int) ((meta >>> 42) & 0xFFFF);
        int method = (int) ((meta >>> 34) & 0xFF);
        return new ZipEntryLocator(part, data[slot + 2], data[slot + 3], data[slot + 4], method, meta & 0xFFFFFFFFL);
    }

    private static long[] key(String path) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(path.getBytes(StandardCharsets.UTF_8));
            ByteBuffer buffer = ByteBuffer.wrap(digest);
            long high = buffer.getLong() | 1L; // 0은 빈 슬롯 표시라 피한다
            return new long[]{high, buffer.getLong()};
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    /** 선형 탐사 오픈 어드레싱. 슬롯 = data[slot .. slot+stride). */
    private static final class Table {
        private final int stride;
        private long[] data;
        private int capacity;
        private long size;

        private Table(int stride) {
            this.stride = stride;
            this.capacity = 1024;
            this.data = new long[capacity * stride];
        }

        /** 새 슬롯 시작 인덱스, 이미 있으면 -1. */
        private int insert(long k1, long k2) {
            if ((size + 1) * 10 > (long) capacity * 6) {
                grow();
            }
            int index = probe(k1, k2);
            int slot = index * stride;
            if (data[slot] != 0) {
                return -1;
            }
            data[slot] = k1;
            data[slot + 1] = k2;
            size++;
            return slot;
        }

        private int find(long k1, long k2) {
            int index = probe(k1, k2);
            int slot = index * stride;
            return data[slot] == 0 ? -1 : slot;
        }

        private int probe(long k1, long k2) {
            int mask = capacity - 1;
            int index = (int) (k2 ^ (k2 >>> 32)) & mask;
            while (true) {
                int slot = index * stride;
                if (data[slot] == 0 || (data[slot] == k1 && data[slot + 1] == k2)) {
                    return index;
                }
                index = (index + 1) & mask;
            }
        }

        private void grow() {
            long next = (long) capacity * 2;
            if (next * stride > Integer.MAX_VALUE - 8) {
                throw new IllegalStateException("in-memory notion export index is full — use a persistent index");
            }
            long[] old = data;
            int oldCapacity = capacity;
            capacity = (int) next;
            data = new long[capacity * stride];
            for (int index = 0; index < oldCapacity; index++) {
                int from = index * stride;
                if (old[from] == 0) {
                    continue;
                }
                int to = probe(old[from], old[from + 1]) * stride;
                System.arraycopy(old, from, data, to, stride);
            }
        }
    }
}
