package com.platform.migrationservice.wiki;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 위키 내부 import API(`/internal/wiki/import`)의 자바 쪽 얼굴.
 *
 * 이 인터페이스가 이관 엔진과 위키 사이의 **유일한** 접점이다 — 엔진은 위키 DB도 저장소도
 * 만지지 않는다. 모든 호출은 잡 요청자를 {@code X-Actor-Id}로 싣고, 위키는 그 명의로 쓴다.
 *
 * 계약의 정본은 설계 문서 §2다. 여기 메서드 하나가 거기 표의 한 줄이다.
 */
public interface WikiImportApi {

    /** 새 문서. 지난 버전을 함께 주면 1..k로 깔고 현재본이 k+1이 된다. */
    PageWritten createPage(long actorId, NewPage page);

    /** 이미 옮긴 문서를 원본의 새 버전으로 갱신한다 — 새 리비전 1건이 쌓인다. */
    PageWritten updatePage(long actorId, long pageId, PageUpdate update);

    /**
     * 버전을 올리지 않고 본문만 갈아 끼운다(첨부 참조 정리). 현재 리비전의 본문도 함께 바뀐다 —
     * 이관은 한 번의 저장이고, 리비전을 하나 더 쌓으면 옮긴 문서마다 "v2 수정됨"이 생긴다.
     */
    void replaceContent(long actorId, long pageId, String content);

    /** 새 리비전을 만들며 본문을 바꾼다(잡 마무리의 링크 정리). */
    void rewriteContent(long actorId, long pageId, String content, String changeNote);

    /**
     * 조건부 본문 갱신(E-2.5) — 본문이 다르고 현재 버전이 expectedVersion과 다르면 409({@link WikiImportCodes#CONFLICT}).
     * 같은 본문이면 위키가 버전과 무관하게 no-op(리비전·이벤트 없음)이라 재전송은 멱등이다.
     */
    default void rewriteContent(long actorId, long pageId, String content, String changeNote, Integer expectedVersion) {
        rewriteContent(actorId, pageId, content, changeNote);
    }

    /** 형제 순번만 갱신한다 — 본문이 그대로면 리비전도 이벤트도 만들 이유가 없다. */
    void reorder(long actorId, long pageId, long sortOrder);

    /**
     * 문서를 다른 부모(null이면 스페이스 루트) 아래로 옮긴다(델타가 원본의 이동을 반영, E-2.11
     * {@code POST /pages/{id}/move} {parentId|null, position?, expectedVersion?}). {@code position}은 새 부모의 형제 목록
     * (옮기는 문서 제외)에서 0부터의 자리, null이면 다른 부모일 때 맨 뒤. 리비전은 만들지 않는다(같은 자리면 UNCHANGED).
     * 409(순환·버전 충돌)·404(문서·대상 부모 없음)·400(블로그 글)은 비재시도 실패다 — 호출부가 경고로 남긴다.
     *
     * @return 위키의 결과 outcome(MOVED / UNCHANGED)
     */
    String movePage(long actorId, long pageId, Long parentId, Integer position, Long expectedVersion);

    /**
     * 스테이징해 둔 파일을 문서의 첨부로 올린다(스트리밍).
     *
     * 같은 이름·같은 checksum이면 위키가 {@code UNCHANGED}로 답하고 새 버전을 쌓지 않는다 —
     * 재이관이 같은 파일로 버전만 늘리는 것을 막는 자리가 여기다.
     */
    UploadedAttachment uploadAttachment(long actorId, long pageId, Path file, String filename,
                                        String contentType, String checksum, Integer sourceVersion);

    /** 원본 댓글 한 건. 알림·자동 구독은 발행되지 않는다. */
    long createComment(long actorId, long pageId, NewComment comment);

    /** 이미 옮긴 댓글이 아직 살아 있는가(사람이 지웠으면 false). */
    boolean commentExists(long actorId, long commentId);

    /**
     * 보기·편집 제한을 통째로 갈아 끼운다. 위키는 권한 검사도 자기 잠금 방지도 하지 않는다 —
     * fail-closed 판정은 엔진이 이미 끝냈다(ADR-W14-07).
     */
    void replaceRestrictions(long actorId, long pageId, List<RestrictionPrincipal> view,
                             List<RestrictionPrincipal> edit);

    /** 대조용 조회. 문서가 없으면 빈 값 — VERIFY가 그것을 ERROR로 보고한다. */
    Optional<ImportedPageView> getPage(long actorId, long pageId);

    /** 제목으로 문서 찾기(링크 해석 보조). 같은 제목이 여럿이면 여러 건이 온다. */
    List<PageRef> findPagesByTitle(long actorId, long spaceId, String title);

    /** 대상 스페이스 존재·이름. 없으면 빈 값. */
    Optional<SpaceRef> getSpace(long actorId, long spaceId);

    /**
     * 위키 첨부 저장소 정보(프리플라이트, W0·W2). 위키가 아직 이 엔드포인트를 모르면(404) 빈 값 —
     * 프리플라이트는 "확인 불가" 경고로 넘어간다.
     */
    default Optional<StorageInfo> storageInfo(long actorId) {
        return Optional.empty();
    }

    /**
     * E-2.1 {@code GET /storage-info}의 엔진이 쓰는 부분.
     *
     * @param writeBackend       LOCAL | S3
     * @param emulator           s3mock 같은 테스트 에뮬레이터인가(D-14 — 대용량 잡 경고)
     * @param defaultUploadMode  presigned | proxy (W2)
     * @param maxAttachmentBytes 이관 경로 첨부 상한(WIKI_IMPORT_MAX_ATTACHMENT_BYTES)
     * @param revisionKeepCount  위키 리비전 보관 개수 — history-versions는 이 값 이하여야 한다(S-51)
     * @param usableBytes        LOCAL 저장소 여유 바이트(S3면 null)
     */
    record StorageInfo(String writeBackend, boolean emulator, String defaultUploadMode, Long maxAttachmentBytes,
                       Integer revisionKeepCount, Long usableBytes) {
    }

    // -- 계약 본문 ---------------------------------------------------

    /**
     * 위키 문서 종류. 원본이 blogpost면 BLOG다 — 트리에 넣으면 날짜순 글이 폴더 밑에 박힌다.
     * JSON 계약은 소문자다(`page`/`blog`) — 위키의 {@code PageType}이 그렇게 직렬화한다.
     */
    enum ImportedPageType {
        PAGE, BLOG;

        public String json() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** 첨부 업로드 결과의 판정. 같은 이름·같은 checksum이면 UNCHANGED다. */
    enum AttachmentOutcome { CREATED, NEW_VERSION, UNCHANGED }

    /**
     * 새 문서 한 건.
     *
     * @param authorId           우리 계정으로 대조된 작성자. 못 찾았으면 잡 요청자다.
     * @param importedAuthorName 대조하지 **못했을 때만** 채운다 — 채워 두면 화면이 계속 "이관됨"으로 보인다.
     */
    record NewPage(long spaceId, Long parentId, ImportedPageType type, String title, String content,
                   Instant createdAt, Instant updatedAt, Long authorId, String importedAuthorName,
                   String sourceUrl, Long sortOrder, List<String> labels, List<NewRevision> revisions,
                   /** 문서 멱등 키(E-2.0, page.import_key). 같은 키 재요청은 기존 문서(EXISTING)가 온다. */
                   String importKey,
                   /** 지난 버전 자리 수 k(E-2.5) — 문서는 k+1판으로 태어나고 이력은 revisions:batch로 채운다. */
                   Integer historySlots) {

        public NewPage {
            labels = labels == null ? List.of() : List.copyOf(labels);
            revisions = revisions == null ? List.of() : List.copyOf(revisions);
            type = type == null ? ImportedPageType.PAGE : type;
        }

        public NewPage(long spaceId, Long parentId, ImportedPageType type, String title, String content,
                       Instant createdAt, Instant updatedAt, Long authorId, String importedAuthorName,
                       String sourceUrl, Long sortOrder, List<String> labels, List<NewRevision> revisions) {
            this(spaceId, parentId, type, title, content, createdAt, updatedAt, authorId, importedAuthorName,
                    sourceUrl, sortOrder, labels, revisions, null, null);
        }
    }

    /** 원본의 지난 버전 하나. 번호는 오래된 것부터 1..k다. */
    record NewRevision(int version, String title, String content, Long editorId, String editorName,
                       Instant savedAt, String changeNote) {
    }

    /**
     * 쓰기 결과. issues는 **위키 쪽에서 난 손실**이다(제목 잘림 등) — 엔진이 자기 보고서로
     * 옮겨 적는다. 여기서 버리면 "옮겼는데 제목이 잘렸다"를 아무도 모른다.
     */
    record PageWritten(long pageId, int version, List<WriteIssue> issues, String outcome) {

        public PageWritten {
            issues = issues == null ? List.of() : List.copyOf(issues);
        }

        public PageWritten(long pageId, int version, List<WriteIssue> issues) {
            this(pageId, version, issues, null);
        }
    }

    /** 위키가 보고한 손실 하나. sourcePath는 엔진이 알고 있으므로(자기가 보낸 항목이다) 오지 않는다. */
    record WriteIssue(String severity, String code) {
    }

    /**
     * 재이관 — 제목·본문을 갱신하고 updatedAt은 원본 것으로 되돌린다.
     *
     * 순번은 여기 없다. 위키 계약이 본문 교체와 순서 변경을 나눠 두었고(리비전이 쌓이는 쓰기와
     * 아닌 쓰기다), 순서만 필요할 때 새 리비전이 생기면 안 된다 — 순번은 `PUT /order`로 따로 간다.
     */
    record PageUpdate(String title, String content, Instant updatedAt, Long editorId,
                      String editorName, String changeNote, String sourceUrl, List<String> labels) {

        public PageUpdate {
            labels = labels == null ? List.of() : List.copyOf(labels);
        }
    }

    record UploadedAttachment(long attachmentId, String inlineUrl, String downloadUrl,
                              AttachmentOutcome outcome) {
    }

    /** @param authorName 대조하지 못했을 때만 채운다(대조된 댓글은 우리 사용자로 보여야 한다). */
    record NewComment(Long parentCommentId, Long authorId, String authorName, String body,
                      Instant createdAt) {
    }

    /** 제한 주체 한 건. type은 USER 또는 TEAM. */
    record RestrictionPrincipal(String type, long id) {
    }

    /** 대조용 응답 — 본문 전체가 아니라 길이만 온다(옮긴 것이 통째로 날아갔는지만 본다). */
    record ImportedPageView(long pageId, long spaceId, Long parentId, String title,
                            ImportedPageType type, int contentLength, int version, long sortOrder,
                            List<String> labels, List<AttachmentView> attachments, long commentCount,
                            /** 첨부 수(E-2.7). 옛 위키가 안 주면 attachments 길이. */
                            long attachmentCount, String importKey) {

        public ImportedPageView {
            labels = labels == null ? List.of() : List.copyOf(labels);
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
        }

        public ImportedPageView(long pageId, long spaceId, Long parentId, String title, ImportedPageType type,
                                int contentLength, int version, long sortOrder, List<String> labels,
                                List<AttachmentView> attachments, long commentCount) {
            this(pageId, spaceId, parentId, title, type, contentLength, version, sortOrder, labels, attachments,
                    commentCount, attachments == null ? 0 : attachments.size(), null);
        }
    }

    record AttachmentView(long id, String filename, String checksum, Long sizeBytes) {
        public AttachmentView(long id, String filename, String checksum) {
            this(id, filename, checksum, null);
        }
    }

    // -- W3 확장(E-2.5~E-2.8, E-2.13, E-2.14) --------------------------------------

    /** 이력 한 판(E-2.5). position 1이 가장 오래된 판. */
    record RevisionChunkEntry(int position, String title, String content, Long editorId, String editorName,
                              Instant savedAt, String changeNote) {
    }

    /** 배치 댓글 한 건(E-2.6). importKey 필수. */
    record BatchComment(String importKey, Long parentCommentId, String parentImportKey, Long authorId,
                        String authorName, String body, Instant createdAt) {
    }

    /** outcome: CREATED · EXISTING · DELETED(사람이 지움 — 되살리지 않는다) · PARENT_NOT_FOUND(commentId null). */
    record BatchCommentResult(String importKey, Long commentId, String outcome) {
    }

    record PagesExist(java.util.Set<Long> existing, java.util.Map<String, Long> byImportKey) {
    }

    record AttachmentPage(List<AttachmentView> attachments, Long nextAfter) {
    }

    record SpaceCreated(long spaceId, String key, String name, String outcome, boolean adminGranted) {
    }

    record SpaceStats(long spaceId, long pageCount, long importedPageCount, long attachmentCount,
                      long attachmentBytes, long commentCount, long revisionCount, long openUploadSessions) {
    }

    record ImportedPageRow(long pageId, String importKey, Long parentId, String title, String type, int version,
                           Instant updatedAt) {
    }

    record ImportedAttachmentRow(long attachmentId, long pageId, String importKey, String filename, long sizeBytes,
                                 String sha256) {
    }

    record KeysetPage<T>(List<T> rows, Long nextAfter) {
    }

    /**
     * imported-attachments 한 쪽(E-2.14) — 커서는 (첨부 id, 원장 id) 쌍이다. 한 첨부에 키가 여럿이면 행도 여럿이라
     * 첨부 id만으로는 쪽 경계에서 행을 잃는다. 둘 다 null이면 마지막 쪽.
     */
    record AttachmentKeyset(List<ImportedAttachmentRow> rows, Long nextAfter, Long nextAfterOrigin) {
    }

    /** outcome: TRASHED · ALREADY_TRASHED · GONE(404 — 이미 없음). */
    record Trashed(long pageId, String outcome, List<Long> trashedIds, List<Long> promotedIds) {
    }

    default List<String> appendRevisions(long actorId, long pageId, List<RevisionChunkEntry> revisions) {
        throw new UnsupportedOperationException();
    }

    default List<BatchCommentResult> createComments(long actorId, long pageId, List<BatchComment> comments) {
        throw new UnsupportedOperationException();
    }

    default PagesExist pagesExist(long actorId, java.util.Collection<Long> ids, java.util.Collection<String> importKeys) {
        throw new UnsupportedOperationException();
    }

    default Optional<ImportedPageView> getPage(long actorId, long pageId, boolean includeAttachments) {
        return getPage(actorId, pageId);
    }

    default AttachmentPage attachments(long actorId, long pageId, long after, int limit) {
        throw new UnsupportedOperationException();
    }

    default SpaceCreated createSpace(long actorId, String key, String name) {
        throw new UnsupportedOperationException();
    }

    default Optional<SpaceStats> spaceStats(long actorId, long spaceId) {
        throw new UnsupportedOperationException();
    }

    default void reindexSpace(long actorId, long spaceId) {
        throw new UnsupportedOperationException();
    }

    default KeysetPage<ImportedPageRow> importedPages(long actorId, long spaceId, long after, int limit) {
        throw new UnsupportedOperationException();
    }

    default AttachmentKeyset importedAttachments(long actorId, long spaceId, long after, long afterOrigin, int limit) {
        throw new UnsupportedOperationException();
    }

    default Trashed trashPage(long actorId, long pageId, String expectedImportKey, boolean cascade) {
        throw new UnsupportedOperationException();
    }

    /** 제목으로 찾은 문서. 응답에 스페이스가 없어(질의한 스페이스 안에서만 찾는다) 그 값을 그대로 채운다. */
    record PageRef(long pageId, long spaceId, String title) {
    }

    record SpaceRef(long spaceId, String key, String name) {
    }
}
