package com.platform.migrationservice.migration.confluence.archive.snapshot;

import com.platform.migrationservice.migration.confluence.archive.ArchiveCodes;
import com.platform.migrationservice.migration.confluence.archive.ArchiveException;
import com.platform.migrationservice.migration.confluence.archive.ArchiveLayout;
import com.platform.migrationservice.migration.confluence.archive.source.ArchiveEntry;
import com.platform.migrationservice.migration.confluence.archive.source.ArchiveSource;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 첨부 메타데이터 → 아카이브 엔트리 스트림.
 *
 * 경로 규칙(Atlassian "Retrieving file attachments from a backup" + Codex 확인):
 * - DC 8.1+·Cloud: `attachments/<문서 id>/<현재본 첨부 id>/<버전>` — 이전 버전도 현재본 폴더 아래 버전 번호 파일
 * - DC 8.0 이하: `attachments/<문서 id>/<첨부 id>` — 버전 leaf 없음(파일)
 * 형식을 descriptor로 단정하지 않고 다음 순서로 찾는다(같은 경로가 한쪽에선 파일, 한쪽에선 폴더라 헷갈리지 않는다):
 * 1. `{pageId}/{originalAttachmentId}/{version}` 2. `{pageId}/{attachmentId}/{version}`
 * 3. `{pageId}/{attachmentId}` 4. `{pageId}/{originalAttachmentId}`
 *
 * 파일 이름은 경로 leaf가 아니라 entities.xml에서 온다(경로 leaf는 버전 번호다).
 * 실패는 서로 다른 코드로 구분한다: 엔트리 없음 / 0바이트 / 크기 불일치(경고만 — 메타데이터가 틀린 경우가 있다).
 */
public final class ArchiveAttachmentLocator {

    private final ArchiveSource source;
    private final ArchiveLayout layout;

    public ArchiveAttachmentLocator(ArchiveSource source, ArchiveLayout layout) {
        this.source = source;
        this.layout = layout;
    }

    /** 찾은 엔트리와 크기 대조 결과. */
    public record Located(ArchiveEntry entry, boolean sizeMismatch) {
    }

    public List<String> candidates(ArchiveAttachmentRef ref) {
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        String base = layout.path("attachments/" + ref.pageId() + "/");
        paths.add(base + ref.originalAttachmentId() + "/" + ref.version());
        paths.add(base + ref.attachmentId() + "/" + ref.version());
        paths.add(base + ref.attachmentId());
        paths.add(base + ref.originalAttachmentId());
        return new ArrayList<>(paths);
    }

    public Located locate(ArchiveAttachmentRef ref) {
        if (!layout.descriptor().backupAttachments()) {
            throw new ArchiveException(ArchiveCodes.ATTACHMENTS_NOT_EXPORTED, ref.key());
        }
        for (String path : candidates(ref)) {
            var entry = source.find(path);
            if (entry.isPresent()) {
                ArchiveEntry e = entry.get();
                if (e.size() == 0 && ref.fileSize() != 0) {
                    throw new ArchiveException(ArchiveCodes.ATTACHMENT_EMPTY, ref.key());
                }
                return new Located(e, ref.fileSize() >= 0 && e.size() != ref.fileSize());
            }
        }
        throw new ArchiveException(ArchiveCodes.ATTACHMENT_ENTRY_MISSING, ref.key());
    }

    /** 바이트 스트림 — 호출부가 닫는다. 메모리에 모으지 말고 그대로 업로드로 흘린다. */
    public InputStream open(Located located) {
        return source.open(located.entry());
    }
}
