package com.platform.migrationservice.wiki;

/**
 * 지금 스레드가 처리 중인 잡의 위키 요청 옵션(W3). 워커가 항목 하나를 처리하는 동안 세우고 끝나면 지운다 —
 * 색인 보류(`X-Import-Defer-Indexing: true`, E-2.0)를 모든 import 쓰기에 일일이 넘기지 않으려는 장치다.
 */
public final class ImportRequestContext {

    private static final ThreadLocal<Boolean> DEFER_INDEXING = new ThreadLocal<>();

    private ImportRequestContext() {
    }

    public static void deferIndexing(boolean defer) {
        if (defer) {
            DEFER_INDEXING.set(Boolean.TRUE);
        } else {
            DEFER_INDEXING.remove();
        }
    }

    public static boolean deferIndexing() {
        return Boolean.TRUE.equals(DEFER_INDEXING.get());
    }

    public static void clear() {
        DEFER_INDEXING.remove();
    }
}
