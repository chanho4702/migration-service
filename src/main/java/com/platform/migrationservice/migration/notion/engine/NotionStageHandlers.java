package com.platform.migrationservice.migration.notion.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.platform.migrationservice.migration.ImportKeys;
import com.platform.migrationservice.migration.confluence.ImportedPageWriter;
import com.platform.migrationservice.migration.confluence.link.MigrationLinkResolver;
import com.platform.migrationservice.migration.confluence.link.MigrationLinkRewriter;
import com.platform.migrationservice.migration.confluence.media.MigrationAttachmentImporter;
import com.platform.migrationservice.migration.ir.DocumentIrMarkdownContext;
import com.platform.migrationservice.migration.ir.DocumentIrMarkdownResult;
import com.platform.migrationservice.migration.ir.DocumentIrMarkdownWriter;
import com.platform.migrationservice.migration.model.MigrationItem;
import com.platform.migrationservice.migration.model.MigrationObjectMapping;
import com.platform.migrationservice.migration.model.MigrationPayloadKind;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationStage;
import com.platform.migrationservice.migration.notion.NotionPageReference;
import com.platform.migrationservice.migration.repository.MigrationIssueRepository;
import com.platform.migrationservice.migration.repository.MigrationItemRepository;
import com.platform.migrationservice.migration.repository.MigrationObjectMappingRepository;
import com.platform.migrationservice.migration.worker.MigrationObjectMappingWriter;
import com.platform.migrationservice.migration.worker.MigrationParentWait;
import com.platform.migrationservice.migration.worker.MigrationStageHandler;
import com.platform.migrationservice.migration.worker.MigrationStageIssue;
import com.platform.migrationservice.migration.worker.MigrationStageOutcome;
import com.platform.migrationservice.migration.worker.MigrationStageWork;
import com.platform.migrationservice.wiki.WikiImportApi;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 노션 두 공급자(내보내기 {@code NOTION_EXPORT}·API {@code NOTION})가 같이 쓰는 NORMALIZE·MEDIA_COPY·RESOLVE·
 * VERIFY. EXTRACT만 공급자마다 다르다({@link NotionExportExtractHandler}·{@link NotionApiExtractHandler}).
 *
 * <h2>object map 키(AC-8.2)</h2>
 * 두 공급자는 {@link MigrationProvider#NOTION} 하나의 이름공간을 쓴다 — 키는 (NOTION, sourceInstanceId,
 * 노션 페이지 id). 그래서 내보내기로 1차를 옮기고 같은 워크스페이스 id로 API 델타를 돌리면 같은 위키 문서를
 * 갱신한다(중복 0). 페이지 id는 IR의 {@code source.objectId}다 — 내보내기는 {@code <article id>}가 정본이다
 * (파일명 32hex는 원장 키 후보일 뿐). 부모는 원장 키끼리(같은 잡의 부모 항목 → 그 대상 문서) 찾으므로 두 값이
 * 달라도 계층은 깨지지 않는다.
 */
@Configuration
@ConditionalOnProperty(name = "platform.migration.notion.handlers-enabled", havingValue = "true", matchIfMissing = true)
public class NotionStageHandlers {

    /** 노션 두 공급자가 공유하는 object map 이름공간. */
    public static final MigrationProvider MAPPING_PROVIDER = MigrationProvider.NOTION;

    @Bean
    MigrationStageHandler notionExportNormalize(NotionStageSupport support) {
        return new Normalize(MigrationProvider.NOTION_EXPORT, support);
    }

    @Bean
    MigrationStageHandler notionApiNormalize(NotionStageSupport support) {
        return new Normalize(MigrationProvider.NOTION, support);
    }

    @Bean
    MigrationStageHandler notionExportMediaCopy(NotionStageSupport support, NotionAttachments attachments,
                                                IssueReset reset, ResolveDependencies deps) {
        return new MediaCopy(MigrationProvider.NOTION_EXPORT, support, attachments, reset, deps);
    }

    @Bean
    MigrationStageHandler notionApiMediaCopy(NotionStageSupport support, NotionAttachments attachments,
                                             IssueReset reset, ResolveDependencies deps) {
        return new MediaCopy(MigrationProvider.NOTION, support, attachments, reset, deps);
    }

    @Bean
    MigrationStageHandler notionExportResolve(ResolveDependencies deps) {
        return new Resolve(MigrationProvider.NOTION_EXPORT, deps);
    }

    @Bean
    MigrationStageHandler notionApiResolve(ResolveDependencies deps) {
        return new Resolve(MigrationProvider.NOTION, deps);
    }

    @Bean
    MigrationStageHandler notionExportVerify(NotionStageSupport support, WikiImportApi wiki) {
        return new Verify(MigrationProvider.NOTION_EXPORT, support, wiki);
    }

    @Bean
    MigrationStageHandler notionApiVerify(NotionStageSupport support, WikiImportApi wiki) {
        return new Verify(MigrationProvider.NOTION, support, wiki);
    }

    /* ── NORMALIZE ───────────────────────────────────────── */

    /** 스냅샷 → IR. 실패는 전부 비재시도(같은 입력이면 같은 결과). */
    static final class Normalize implements MigrationStageHandler {
        private final MigrationProvider provider;
        private final NotionStageSupport support;

        Normalize(MigrationProvider provider, NotionStageSupport support) {
            this.provider = provider;
            this.support = support;
        }

        @Override
        public MigrationProvider provider() {
            return provider;
        }

        @Override
        public MigrationStage stage() {
            return MigrationStage.NORMALIZE;
        }

        @Override
        public MigrationStageOutcome handle(MigrationStageWork work) {
            return MigrationStageOutcome.ok(support.normalize(work).issues());
        }
    }

    /* ── MEDIA_COPY ──────────────────────────────────────── */

    /**
     * 이 항목의 첨부를 엔진 W2 경로로 스테이징한다(지문 계산 — 내보내기는 zip 엔트리 1차 패스, API는 새 URL로 받아
     * 스풀). 지문을 아는 첨부가 생기면 IR을 다시 만든다 — 첫 정규화가 "옮기지 못한 첨부"로 남긴 자리가 진짜 첨부가
     * 된다(DC MEDIA_COPY와 같은 재정규화 규칙). 그때 첫 패스의 첨부 누락 이슈는 틀린 말이 되므로 지운다.
     * 위키 업로드는 문서가 생긴 뒤 RESOLVE가 한다.
     *
     * <p>원본이 그대로고 대상 문서가 살아 있으면(RESOLVE도 손대지 않을 문서) 받지 않고 이번 잡의 blob을 닫는다.</p>
     */
    static final class MediaCopy implements MigrationStageHandler {
        private final MigrationProvider provider;
        private final NotionStageSupport support;
        private final NotionAttachments attachments;
        private final IssueReset reset;
        private final ResolveDependencies deps;

        MediaCopy(MigrationProvider provider, NotionStageSupport support, NotionAttachments attachments,
                  IssueReset reset, ResolveDependencies deps) {
            this.provider = provider;
            this.support = support;
            this.attachments = attachments;
            this.reset = reset;
            this.deps = deps;
        }

        @Override
        public MigrationProvider provider() {
            return provider;
        }

        @Override
        public MigrationStage stage() {
            return MigrationStage.MEDIA_COPY;
        }

        @Override
        public MigrationStageOutcome handle(MigrationStageWork work) {
            if (support.blobs().forItem(work.jobId(), work.itemId()).isEmpty()) {
                return MigrationStageOutcome.ok();
            }
            if (work.dryRun()) {
                // dry-run은 한 바이트도 받지 않는다(M-02) — 담긴 blob은 닫아 잡이 마감되게 한다
                attachments.skipUnchanged(work);
                return MigrationStageOutcome.ok();
            }
            if (Resolve.unchanged(deps, work)) {
                if (!support.blobs().ledger().hasOpen(work.jobId(), work.itemId())) {
                    attachments.skipUnchanged(work);
                    return MigrationStageOutcome.ok();
                }
                // 첨부 재시도(blobs/retry) — 문서는 그대로지만 열린 첨부는 받는다(끝난 첨부는 stage가 건너뛴다)
            }
            NotionAttachments.StageResult staged = attachments.stage(work);
            List<MigrationStageIssue> issues = new ArrayList<>(staged.issues());
            if (staged.resolvable()) {
                reset.clearMediaNotCopied(work.itemId());
                issues.addAll(support.normalize(work).issues());
            }
            return MigrationStageOutcome.ok(issues);
        }
    }

    /** 재정규화 전 첫 패스의 첨부 누락 이슈 지우기 — handler는 트랜잭션 밖이라 스스로 연다. */
    @Component
    public static class IssueReset {
        private final MigrationIssueRepository issues;

        IssueReset(MigrationIssueRepository issues) {
            this.issues = issues;
        }

        @Transactional(propagation = Propagation.REQUIRES_NEW)
        public int clearMediaNotCopied(long itemId) {
            return issues.deleteByItemIdAndCodeStartingWith(itemId, "NOTION_MEDIA_NOT_COPIED");
        }
    }

    /* ── RESOLVE ─────────────────────────────────────────── */

    @Component
    public static class ResolveDependencies {
        final NotionStageSupport support;
        final DocumentIrMarkdownWriter markdownWriter;
        final ImportedPageWriter pageWriter;
        final MigrationObjectMappingWriter objectMappings;
        final MigrationObjectMappingRepository mappings;
        final MigrationItemRepository items;
        final MigrationParentWait parentWait;
        final WikiImportApi wiki;
        final NotionAttachments attachments;
        final MigrationAttachmentImporter attachmentImporter;
        final MigrationLinkRewriter linkRewriter;
        final com.platform.migrationservice.migration.delta.PageMoves moves;

        ResolveDependencies(NotionStageSupport support, DocumentIrMarkdownWriter markdownWriter,
                            ImportedPageWriter pageWriter, MigrationObjectMappingWriter objectMappings,
                            MigrationObjectMappingRepository mappings, MigrationItemRepository items,
                            MigrationParentWait parentWait, WikiImportApi wiki, NotionAttachments attachments,
                            MigrationAttachmentImporter attachmentImporter, MigrationLinkRewriter linkRewriter,
                            com.platform.migrationservice.migration.delta.PageMoves moves) {
            this.support = support;
            this.markdownWriter = markdownWriter;
            this.pageWriter = pageWriter;
            this.objectMappings = objectMappings;
            this.mappings = mappings;
            this.items = items;
            this.parentWait = parentWait;
            this.wiki = wiki;
            this.attachments = attachments;
            this.attachmentImporter = attachmentImporter;
            this.linkRewriter = linkRewriter;
            this.moves = moves;
        }
    }

    /**
     * IR → 마크다운 → 위키 문서. 재실행 규칙은 DC와 같다 — 같은 원본·같은 상태면 아무것도 다시 쓰지 않고, 바뀌었으면
     * 새 리비전으로 갱신한다. 문서를 만든 직후 object map에 못박아 재시도가 중복 문서를 만들지 않게 한다.
     *
     * <p>본문의 {@code notion-page:<id>} 링크는 그대로 둔다 — 잡 마무리의 링크 정리(W5)가 object map으로 위키
     * 링크로 바꾼다. 첨부 참조는 전송된 것만 {@code attachment:파일명}으로 나온다(위키 첨부 연결은 W2와 함께).</p>
     */
    static final class Resolve implements MigrationStageHandler {
        private final MigrationProvider provider;
        private final ResolveDependencies deps;

        Resolve(MigrationProvider provider, ResolveDependencies deps) {
            this.provider = provider;
            this.deps = deps;
        }

        @Override
        public MigrationProvider provider() {
            return provider;
        }

        @Override
        public MigrationStage stage() {
            return MigrationStage.RESOLVE;
        }

        @Override
        public MigrationStageOutcome handle(MigrationStageWork work) {
            JsonNode ir = deps.support.readJson(
                    deps.support.payloads().require(work.itemId(), MigrationPayloadKind.IR).body(),
                    NotionIssues.IR_INVALID);
            DocumentIrMarkdownResult rendered = deps.markdownWriter.write(ir, DocumentIrMarkdownContext.none());
            deps.support.payloads().write(work.jobId(), work.itemId(), MigrationPayloadKind.MARKDOWN, rendered.markdown());
            List<MigrationStageIssue> issues = new ArrayList<>(rendered.issues());
            if (work.dryRun()) {
                return MigrationStageOutcome.ok(issues);
            }
            long actorId = work.requestedBy();
            // 이미 옮겨진 노션 페이지로 가는 링크는 지금 위키 주소로 — 못 찾은 것은 notion-page: 임시 링크로 남아 잡 마무리의
            // 링크 정리가 마저 잇는다(Codex 65 P1). 산출물은 "이 문서에 마지막으로 쓴 본문"이어야 정리 pass가 찾는다 —
            // 원본이 그대로라 다시 쓰지 않는 문서도 해석한 본문을 남긴다(아니면 정리 pass가 같은 본문을 리비전으로 또 쌓는다).
            MigrationLinkRewriter.Result linked = deps.linkRewriter.rewriteNotionLinks(rendered.markdown(),
                    new MigrationLinkResolver.Context(MAPPING_PROVIDER, work.sourceInstanceId(), null,
                            work.targetSpaceId(), actorId, false));
            issues.addAll(linked.issues());
            String markdown = linked.markdown();
            deps.support.payloads().write(work.jobId(), work.itemId(), MigrationPayloadKind.MARKDOWN, markdown);
            String canonicalId = canonicalId(ir, work);
            String mappingKey = MigrationObjectMapping.sourceKeyFor(MAPPING_PROVIDER, work.sourceInstanceId(),
                    canonicalId);
            Optional<MigrationObjectMapping> existing = deps.mappings.findBySourceKey(mappingKey);
            Long existingPageId = existing.map(MigrationObjectMapping::getTargetPageId)
                    .filter(pageId -> pageId != null && deps.wiki.getPage(actorId, pageId).isPresent())
                    .orElse(null);
            if (existingPageId != null && work.sourceChecksum().equals(existing.orElseThrow().getSourceChecksum())) {
                placeMoved(work, existingPageId, issues);
                if (deps.support.blobs().ledger().hasOpen(work.jobId(), work.itemId())) {
                    // 첨부 재시도(blobs/retry, BE1 계약) — 문서는 다시 쓰지 않고(새 리비전 없음) 남은 첨부만 올려 본문
                    // 참조를 고친다. 열린 blob을 SKIPPED로 닫으면 재시도한 첨부가 조용히 사라진다.
                    issues.addAll(attachBody(work, existingPageId, markdown));
                } else {
                    deps.attachments.skipUnchanged(work);
                }
                return MigrationStageOutcome.page(existingPageId, issues);
            }


            Instant updatedAt = parseInstant(ir.path("source").path("sourceVersion").asText(""));
            Instant timestamp = updatedAt == null ? work.now() : updatedAt;
            ImportedPageWriter.ImportedPage page = new ImportedPageWriter.ImportedPage(work.targetSpaceId(),
                    parent(work, issues), canonicalId, ir.path("title").asText(""), markdown, actorId,
                    "Notion", false, NotionPageReference.notionUrl(canonicalId), timestamp, timestamp, List.of(),
                    work.siblingOrder(), WikiImportApi.ImportedPageType.PAGE, List.of(),
                    // 노션 두 공급자는 같은 키 계열("notion") — 내보내기 뒤 API 델타가 위키에서도 같은 문서다
                    ImportKeys.page(provider, work.sourceInstanceId(), canonicalId));
            long pageId;
            if (existingPageId != null) {
                ImportedPageWriter.ImportResult result = deps.pageWriter.update(actorId, existingPageId, page,
                        provider == MigrationProvider.NOTION ? "노션 API 재이관" : "노션 내보내기 재이관");
                pageId = result.pageId();
                issues.addAll(result.issues());
                if (deps.moves.pending(work)) {
                    placeMoved(work, existingPageId, issues);
                }
            } else {
                ImportedPageWriter.ImportResult result = deps.pageWriter.create(actorId, page);
                pageId = result.pageId();
                issues.addAll(result.issues());
                // 지운 대상을 원본의 지금 부모 아래 새로 만들었다 — 남은 이동 표시는 끝났다(77 #4)
                deps.moves.clear(work);
            }
            deps.objectMappings.bindTargetPage(MAPPING_PROVIDER, work.sourceInstanceId(), canonicalId, pageId,
                    work.jobId());
            issues.addAll(attachBody(work, pageId, markdown));
            deps.objectMappings.upsert(MAPPING_PROVIDER, work.sourceInstanceId(), canonicalId, work.sourceVersion(),
                    work.sourceChecksum(), pageId, work.jobId());
            return MigrationStageOutcome.page(pageId, issues);
        }

        /**
         * 부모 = 같은 잡의 부모 항목이 만든 문서. 원장 키로 찾고(내보내기의 파일명 id든 article id든 같은 원장 키),
         * 없으면 object map(다른 잡·델타가 옮긴 부모), 그래도 없으면 부모가 아직 처리 중일 때만 기다린다. 데드레터·잡 밖·
         * 대기 상한이면 루트에 두고 경고한다(문서를 버리지 않는다).
         */
        /**
         * 델타가 원본의 이동을 표시했으면 원본의 지금 부모 아래로 옮긴다(Codex 72 #9) — 아니면 순번만. 부모 항목이 아직
         * 처리 중이면 부모 대기가 먼저 걸려 부모가 먼저 옮겨진다.
         */
        private void placeMoved(MigrationStageWork work, long pageId, List<MigrationStageIssue> issues) {
            if (!deps.moves.pending(work)) {
                deps.pageWriter.resequence(work.requestedBy(), pageId, work.siblingOrder());
                return;
            }
            String parentExternalId = deps.items.findByJobIdAndSourceKey(work.jobId(),
                            MigrationItem.sourceKeyFor(work.externalObjectId()))
                    .map(MigrationItem::getParentExternalId)
                    .orElse(null);
            if (parentExternalId == null || parentExternalId.isBlank()) {
                deps.moves.place(work, pageId, null, true, deps.pageWriter, issues);
                return;
            }
            long actorId = work.requestedBy();
            Optional<Long> parent = deps.items.findByJobIdAndSourceKey(work.jobId(),
                            MigrationItem.sourceKeyFor(parentExternalId))
                    .map(MigrationItem::getTargetPageId)
                    .or(() -> deps.mappings.findBySourceKey(MigrationObjectMapping.sourceKeyFor(MAPPING_PROVIDER,
                                    work.sourceInstanceId(), parentExternalId))
                            .map(MigrationObjectMapping::getTargetPageId))
                    .filter(id -> deps.wiki.getPage(actorId, id).isPresent());
            if (parent.isEmpty()) {
                deps.parentWait.awaitParent(work, parentExternalId);
            }
            deps.moves.place(work, pageId, parent.orElse(null), parent.isPresent(), deps.pageWriter, issues);
        }

        private Long parent(MigrationStageWork work, List<MigrationStageIssue> issues) {
            String parentExternalId = deps.items.findByJobIdAndSourceKey(work.jobId(),
                            MigrationItem.sourceKeyFor(work.externalObjectId()))
                    .map(MigrationItem::getParentExternalId)
                    .orElse(null);
            if (parentExternalId == null || parentExternalId.isBlank()) {
                return null;
            }
            long actorId = work.requestedBy();
            Optional<Long> fromLedger = deps.items.findByJobIdAndSourceKey(work.jobId(),
                            MigrationItem.sourceKeyFor(parentExternalId))
                    .map(MigrationItem::getTargetPageId);
            Optional<Long> parent = fromLedger.or(() -> deps.mappings.findBySourceKey(
                            MigrationObjectMapping.sourceKeyFor(MAPPING_PROVIDER, work.sourceInstanceId(),
                                    parentExternalId))
                    .map(MigrationObjectMapping::getTargetPageId))
                    .filter(id -> deps.wiki.getPage(actorId, id).isPresent());
            if (parent.isPresent()) {
                return parent.get();
            }
            deps.parentWait.awaitParent(work, parentExternalId);
            issues.add(MigrationStageIssue.warning(NotionIssues.PARENT_NOT_FOUND, "page:" + parentExternalId));
            return null;
        }

        /**
         * 첨부를 이 문서에 확정하고 본문의 {@code attachment:파일명} 참조를 위키가 준 주소로 바꾼다 — 첨부는 페이지에
         * 매달리고 본문 참조는 첨부 id로 걸리므로 "문서 → 첨부 → 본문 정리" 순서다(새 리비전 없이 본문만).
         */
        private List<MigrationStageIssue> attachBody(MigrationStageWork work, long pageId, String markdown) {
            MigrationAttachmentImporter.Registered registered = deps.attachments.upload(work, pageId);
            List<MigrationStageIssue> issues = new ArrayList<>(registered.issues());
            MigrationAttachmentImporter.Rewritten rewritten = deps.attachmentImporter.rewrite(markdown, registered);
            issues.addAll(rewritten.issues());
            if (!rewritten.markdown().equals(markdown)) {
                deps.pageWriter.rewriteBody(work.requestedBy(), pageId, rewritten.markdown());
                deps.support.payloads().write(work.jobId(), work.itemId(), MigrationPayloadKind.MARKDOWN, rewritten.markdown());
            }
            return issues;
        }

        /** 원본도 그대로고 대상 문서도 살아 있는가(RESOLVE의 멱등 판정) — MEDIA_COPY가 받기 전에 본다. */
        static boolean unchanged(ResolveDependencies deps, MigrationStageWork work) {
            Optional<String> canonical = deps.support.payloads().read(work.itemId(), MigrationPayloadKind.IR)
                    .map(payload -> deps.support.readJson(payload.body(), NotionIssues.IR_INVALID))
                    .map(ir -> canonicalId(ir, work));
            if (canonical.isEmpty()) {
                return false;
            }
            return deps.mappings.findBySourceKey(MigrationObjectMapping.sourceKeyFor(MAPPING_PROVIDER,
                            work.sourceInstanceId(), canonical.get()))
                    .filter(mapping -> work.sourceChecksum().equals(mapping.getSourceChecksum()))
                    .map(MigrationObjectMapping::getTargetPageId)
                    .filter(id -> id != null && deps.wiki.getPage(work.requestedBy(), id).isPresent())
                    .isPresent();
        }

        private static String canonicalId(JsonNode ir, MigrationStageWork work) {
            String objectId = ir.path("source").path("objectId").asText("");
            return objectId.isBlank() ? work.externalObjectId() : objectId;
        }

        private static Instant parseInstant(String value) {
            if (value == null || value.isBlank() || value.startsWith("export:")) {
                return null;
            }
            try {
                return OffsetDateTime.parse(value).toInstant();
            } catch (DateTimeParseException exception) {
                return null;
            }
        }
    }

    /* ── VERIFY ──────────────────────────────────────────── */

    /** 옮긴 문서가 보이는가 — 제목·본문 길이만 대조한다. 어긋남은 ERROR 이슈(항목은 끝낸다). */
    static final class Verify implements MigrationStageHandler {
        private final MigrationProvider provider;
        private final NotionStageSupport support;
        private final WikiImportApi wiki;

        Verify(MigrationProvider provider, NotionStageSupport support, WikiImportApi wiki) {
            this.provider = provider;
            this.support = support;
            this.wiki = wiki;
        }

        @Override
        public MigrationProvider provider() {
            return provider;
        }

        @Override
        public MigrationStage stage() {
            return MigrationStage.VERIFY;
        }

        @Override
        public MigrationStageOutcome handle(MigrationStageWork work) {
            String reference = "page:" + work.externalObjectId();
            List<MigrationStageIssue> issues = new ArrayList<>();
            if (work.dryRun()) {
                if (support.payloads().read(work.itemId(), MigrationPayloadKind.MARKDOWN).isEmpty()) {
                    issues.add(MigrationStageIssue.error(NotionIssues.VERIFY_MARKDOWN_MISSING, reference));
                }
                return MigrationStageOutcome.ok(issues);
            }
            Long pageId = work.targetPageId();
            Optional<WikiImportApi.ImportedPageView> page = pageId == null ? Optional.empty()
                    : wiki.getPage(work.requestedBy(), pageId);
            if (page.isEmpty()) {
                issues.add(MigrationStageIssue.error(NotionIssues.VERIFY_PAGE_MISSING, reference));
                return MigrationStageOutcome.ok(issues);
            }
            JsonNode ir = support.readJson(support.payloads().require(work.itemId(), MigrationPayloadKind.IR).body(),
                    NotionIssues.IR_INVALID);
            String expected = ir.path("title").asText("").trim();
            if (expected.length() > ImportedPageWriter.MAX_TITLE_LENGTH) {
                expected = expected.substring(0, ImportedPageWriter.MAX_TITLE_LENGTH);
            }
            if (!expected.isEmpty() && !expected.equals(page.get().title())) {
                issues.add(MigrationStageIssue.error(NotionIssues.VERIFY_TITLE_MISMATCH, reference));
            }
            String markdown = support.payloads().read(work.itemId(), MigrationPayloadKind.MARKDOWN)
                    .map(payload -> payload.body()).orElse("");
            if (page.get().contentLength() == 0 && !markdown.isBlank()) {
                issues.add(MigrationStageIssue.error(NotionIssues.VERIFY_BODY_EMPTY, reference));
            }
            return MigrationStageOutcome.page(pageId, issues);
        }
    }
}
