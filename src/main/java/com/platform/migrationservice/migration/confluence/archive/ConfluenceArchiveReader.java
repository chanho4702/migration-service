package com.platform.migrationservice.migration.confluence.archive;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.migration.confluence.archive.index.ConfluenceArchiveIndex;
import com.platform.migrationservice.migration.confluence.archive.index.ConfluenceArchiveIndexer;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchiveAttachmentLocator;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchiveAttachmentRef;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchivePageBundle;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchivePageSummary;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ConfluenceArchiveAssembler;
import com.platform.migrationservice.migration.confluence.archive.source.ArchiveSource;
import com.platform.migrationservice.migration.confluence.archive.source.ArchiveSourceResolver;

import java.io.Closeable;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.List;
import java.util.function.Consumer;

/**
 * 컨플루언스 XML 내보내기 아카이브 하나에 대한 **얇은 포트**(엔진 확장 지점이 정해지기 전의 연결면).
 *
 * 엔진 쪽 핸들러 어댑터는 이것만 알면 된다:
 * - DISCOVERY: {@link #forEachPage} → {@link ArchivePageSummary#toContentSummary()} → 기존 intake
 * - EXTRACT: {@link #assemble} → {@code snapshot}을 SNAPSHOT payload로, 댓글·지난 버전 목록은 기존 변환 규칙으로
 * - MEDIA_COPY: {@link #locate} + {@link #openAttachment} → 위키 업로드로 스트리밍(W2 BlobTransfer)
 *
 * 잡 하나에 하나를 열어 두고 여러 워커가 함께 쓴다(스레드 안전). 색인은 workDir에 남아 재시작 때 재사용된다.
 */
public final class ConfluenceArchiveReader implements Closeable {

    private final ArchiveSource source;
    private final ConfluenceArchiveIndex index;
    private final ConfluenceArchiveAssembler assembler;
    private final ArchiveAttachmentLocator attachments;

    private ConfluenceArchiveReader(ArchiveSource source, ConfluenceArchiveIndex index, ObjectMapper mapper,
                                    ZoneId serverZone) {
        this.source = source;
        this.index = index;
        this.assembler = new ConfluenceArchiveAssembler(index, mapper, serverZone);
        this.attachments = new ArchiveAttachmentLocator(source, index.layout());
    }

    /**
     * @param location 잡 소스(마운트 상대 경로 또는 s3 URI)
     * @param workDir  잡 전용 작업 디렉터리(스테이징 볼륨 아래 `archive/{jobId}`)
     */
    public static ConfluenceArchiveReader open(ArchiveSourceResolver resolver, String location, Path workDir,
                                               ArchiveLimits limits, ObjectMapper mapper, ZoneId serverZone) {
        ArchiveSource source = resolver.resolve(location, workDir.resolve("zip"));
        try {
            ConfluenceArchiveIndex index = new ConfluenceArchiveIndexer(limits)
                    .buildOrOpen(source, workDir.resolve("entities"));
            return new ConfluenceArchiveReader(source, index, mapper, serverZone);
        } catch (RuntimeException e) {
            source.close();
            throw e;
        }
    }

    /** 이미 연 소스로(테스트·다른 리졸버). */
    public static ConfluenceArchiveReader open(ArchiveSource source, Path workDir, ArchiveLimits limits,
                                               ObjectMapper mapper, ZoneId serverZone) {
        ConfluenceArchiveIndex index = new ConfluenceArchiveIndexer(limits).buildOrOpen(source, workDir);
        return new ConfluenceArchiveReader(source, index, mapper, serverZone);
    }

    public ExportDescriptor descriptor() {
        return index.layout().descriptor();
    }

    public ConfluenceArchiveIndex index() {
        return index;
    }

    public void forEachPage(String spaceKey, Consumer<ArchivePageSummary> sink) {
        assembler.forEachPage(spaceKey, sink);
    }

    public void forEachPageAfter(String spaceKey, String afterId, Consumer<ArchivePageSummary> sink) {
        assembler.forEachPageAfter(spaceKey, afterId, sink);
    }

    public ArchivePageBundle assemble(String pageId, int historyVersions, boolean attachmentHistory) {
        return assembler.assemble(pageId, historyVersions, attachmentHistory);
    }

    public ArchiveAttachmentLocator.Located locate(ArchiveAttachmentRef ref) {
        return attachments.locate(ref);
    }

    public InputStream openAttachment(ArchiveAttachmentLocator.Located located) {
        return attachments.open(located);
    }

    /** 소스 스캔(zip 엔트리 거부 등) + 색인 이슈. */
    public List<ArchiveIssue> scanIssues() {
        List<ArchiveIssue> out = new java.util.ArrayList<>(source.scanIssues());
        out.addAll(index.scanIssues());
        return out;
    }

    @Override
    public void close() {
        index.close();
        source.close();
    }
}
