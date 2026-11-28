package com.platform.migrationservice.migration.confluence.archive.engine;

import com.platform.migrationservice.migration.blob.BlobSource;
import com.platform.migrationservice.migration.blob.BlobSourceOpener;
import com.platform.migrationservice.migration.blob.BlobTransferPort;
import com.platform.migrationservice.migration.confluence.archive.ArchiveException;
import com.platform.migrationservice.migration.confluence.archive.ConfluenceArchiveReader;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchiveAttachmentLocator;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchiveAttachmentRef;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 첨부 바이트 열기 전략 `CONFLUENCE_ARCHIVE`(X-8b) — blob locator를 아카이브 엔트리 스트림으로 연다.
 *
 * <ul>
 *   <li>{@link #open}은 locator만 해석한다(IO 없음). 엔트리 찾기·열기는 {@link BlobSource#open(long)} 안에서 한다 —
 *       스풀·지문이 남아 있으면 엔진이 부르지 않는다.</li>
 *   <li>반복 읽기: 압축 안 된(STORED) 엔트리·풀린 디렉터리는 true(엔진이 스풀 없이 해시 1회 + 파트 재읽기).
 *       DEFLATE 엔트리는 offset 재읽기가 처음부터 다시 푸는 것이라 false로 두고 엔진이 스풀한다.</li>
 *   <li>실패: 엔트리 없음·0바이트·첨부 미포함 내보내기·폭탄·CRC는 permanent(그 첨부만 데드레터), 읽기 IO는 retryable.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class ConfluenceArchiveBlobSourceOpener implements BlobSourceOpener {

    public static final String KIND = "CONFLUENCE_ARCHIVE";

    private final ConfluenceArchiveSessions sessions;
    private final MigrationSourceRepository sources;

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public BlobSource open(Context context) {
        ArchiveAttachmentRef ref;
        try {
            ref = ConfluenceArchiveBlobLedger.refOf(context.locator().toString());
        } catch (IllegalArgumentException e) {
            throw MigrationStageException.permanent(BlobTransferPort.UNSUPPORTED);
        }
        long jobId = context.jobId();
        return new BlobSource() {
            private volatile ArchiveAttachmentLocator.Located located;

            private MigrationSource source() {
                return context.source() != null ? context.source()
                        : sources.findById(jobId).orElseThrow(
                                () -> MigrationStageException.permanent(ConfluenceArchiveIssues.LOCATION_INVALID));
            }

            private ArchiveAttachmentLocator.Located locate(ConfluenceArchiveReader reader) {
                try {
                    ArchiveAttachmentLocator.Located l = reader.locate(ref);
                    located = l;
                    return l;
                } catch (ArchiveException e) {
                    throw e.toStageException();
                }
            }

            /**
             * 스트림마다 세션을 빌려 스트림을 닫을 때 반납한다 — 전송 중에 다른 잡이 세션을 정리해도 이 채널은 닫히지 않는다
             * (리뷰 72 #8).
             */
            @Override
            public InputStream open(long offset) throws IOException {
                ConfluenceArchiveSessions.Lease lease = sessions.lease(jobId, source());
                InputStream in;
                try {
                    ArchiveAttachmentLocator.Located l = locate(lease.reader());
                    in = lease.reader().openAttachment(l);
                    if (offset > 0) {
                        in.skipNBytes(offset);
                    }
                } catch (IOException | RuntimeException e) {
                    lease.close();
                    if (e instanceof ArchiveException ae) {
                        throw ae.toStageException();
                    }
                    throw e;
                }
                InputStream entry = in;
                return new FilterInputStream(entry) {
                    @Override
                    public void close() throws IOException {
                        try {
                            super.close();
                        } finally {
                            lease.close();
                        }
                    }
                };
            }

            @Override
            public boolean repeatable() {
                ArchiveAttachmentLocator.Located l = located;
                if (l == null) {
                    try (ConfluenceArchiveSessions.Lease lease = sessions.lease(jobId, source())) {
                        l = locate(lease.reader());
                    }
                }
                return l.entry().compressedSize() == l.entry().size();
            }

            @Override
            public Long size() {
                ArchiveAttachmentLocator.Located l = located;
                return l == null ? (ref.fileSize() >= 0 ? ref.fileSize() : null) : l.entry().size();
            }
        };
    }
}
