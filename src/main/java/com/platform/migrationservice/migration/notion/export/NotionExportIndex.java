package com.platform.migrationservice.migration.notion.export;

import java.util.Optional;

/**
 * 가상 트리 색인 포트 — 정본 경로 → (페이지 id, 엔트리 좌표).
 *
 * <p>경로 문자열을 저장하지 않아도 되는 형태로 정의했다. 조회는 항상 "이 경로가 있느냐"이고, 경로
 * 목록을 다시 훑어야 할 때는 아카이브 중앙 디렉터리를 다시 읽는다(순차 읽기라 싸다). 그래서 구현은
 * 해시 키만 들고 있어도 된다.</p>
 *
 * <ul>
 *   <li>{@link InMemoryNotionExportIndex} — 해시 키 + long 배열. 페이지당 약 130바이트(10만 페이지 ≈ 13MB).</li>
 *   <li>원장 연결 시(BE1 E-1): 같은 포트를 {@code migration_archive_object}류 테이블로 구현하면
 *       수천만 엔트리도 힙과 무관해진다. 이 패키지는 포트만 의존한다.</li>
 * </ul>
 */
public interface NotionExportIndex {

    /** 페이지(.html) 등록. 같은 경로가 이미 있으면(파트 간 중복) false — 처음 것을 유지한다. */
    boolean putPage(String path, String pageId, boolean syntheticId, ZipEntryLocator locator);

    /** 첨부·이미지 등 페이지가 아닌 파일. 중복이면 false. */
    boolean putAsset(String path, ZipEntryLocator locator);

    Optional<PageEntry> page(String path);

    Optional<ZipEntryLocator> asset(String path);

    /** {@code index.html}(사이트맵)이 알려 준 부모. 디렉터리 구조보다 우선한다(기획 §C-4). */
    void setSitemapParent(String childPath, String parentPageId);

    long pageCount();

    long assetCount();

    /**
     * 버퍼에 쌓인 쓰기를 내보낸다. 원장 구현은 배치(1,000건)로 넣으므로 {@code put*}의 반환값이 중복을 즉시 알 수
     * 없다 — 발견 단계가 끝에 한 번 부르고, 그 뒤의 {@link #pageCount()}·{@link #assetCount()}·{@link #duplicates()}가
     * 정확한 값이다. 메모리 구현은 할 일이 없다.
     */
    default void flush() {
    }

    /** {@link #flush()} 때 알게 된 파트 간 중복 경로 수(즉시 판정하는 구현은 0 — put이 false로 알렸다). */
    default long duplicates() {
        return 0;
    }

    /** 여러 경로를 한 번에 — 원장 구현은 질의 한 번(ANY 배열)으로 푼다. 없는 경로는 결과에 없다. */
    default java.util.Map<String, PageEntry> pages(java.util.Collection<String> paths) {
        java.util.Map<String, PageEntry> found = new java.util.HashMap<>();
        for (String path : paths) {
            page(path).ifPresent(entry -> found.put(path, entry));
        }
        return found;
    }

    /**
     * @param pageId         정본 UUID(파일명 후보 또는 경로에서 만든 합성 id)
     * @param syntheticId    파일명에 id가 없어 경로로 만든 id인가 — API 델타와 대조되지 않는다
     * @param sitemapParentId 사이트맵이 준 부모 id(없으면 null)
     */
    record PageEntry(String pageId, boolean syntheticId, ZipEntryLocator locator, String sitemapParentId) {
    }
}
