package com.platform.migrationservice.migration.blob;

/**
 * blob 원장 변경 펜싱 문맥(Codex 64 #5). blob은 따로 claim하지 않고 부모 문서 항목의 점유에 매달린다 — 워커가 항목을
 * 처리하는 동안 이 스레드에 (job, item, claim token)을 걸어 두면 {@link BlobLedger}의 모든 변경이 "부모 항목이 아직
 * 이 토큰으로 RUNNING인가"를 같은 문장에서 확인한다. 점유를 잃은 옛 노드의 늦은 쓰기(스테이징 지문·세션·파트·완료·
 * 데드레터)는 0건이 되고 {@link #LOST}로 멈춘다 — 새 소유자의 상태를 덮지 않는다.
 *
 * <p>문맥이 없으면(운영 API·도구·단위 테스트) 펜싱 없이 그대로 쓴다.
 */
public final class BlobFence {

    /** 부모 항목의 점유를 잃었다 — 결과는 워커의 펜싱된 기록이 버린다. */
    public static final String LOST = "BLOB_FENCE_LOST";

    public record Context(long jobId, long itemId, String claimToken) {
    }

    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();

    private BlobFence() {
    }

    public static void set(long jobId, long itemId, String claimToken) {
        CURRENT.set(new Context(jobId, itemId, claimToken));
    }

    public static Context current() {
        return CURRENT.get();
    }

    public static void clear() {
        CURRENT.remove();
    }
}
