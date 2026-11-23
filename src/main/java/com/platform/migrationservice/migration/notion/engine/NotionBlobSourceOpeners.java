package com.platform.migrationservice.migration.notion.engine;

import com.platform.migrationservice.migration.blob.BlobSource;
import com.platform.migrationservice.migration.blob.BlobSourceOpener;
import com.platform.migrationservice.migration.blob.BlobTransferPort;
import com.platform.migrationservice.migration.notion.api.NotionApiException;
import com.platform.migrationservice.migration.notion.api.NotionFileDownloader;
import com.platform.migrationservice.migration.notion.api.NotionFileLocator;
import com.platform.migrationservice.migration.notion.export.NotionArchive;
import com.platform.migrationservice.migration.notion.export.NotionExportException;
import com.platform.migrationservice.migration.notion.export.ZipEntryLocator;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.io.InputStream;

/**
 * 노션 원본을 엔진 통합 전송 포트({@link BlobTransferPort})의 {@link BlobSourceOpener}로. locator의 {@code kind}로 고른다.
 *
 * <ul>
 *   <li>{@value #EXPORT_ENTRY} — {@code {"kind","key","path","locator":"notion-export:p=…"}}. zip 엔트리라 다시 읽을 수
 *       있다(repeatable): 엔진이 스풀 없이 1차 패스로 해시만 계산하고 업로드 때 엔트리를 다시 연다(크기·CRC 검증 스트림).
 *       아카이브는 잡의 내보내기 세션({@link NotionExportSessions})에서 연다.</li>
 *   <li>{@value #FILE} — {@code {"kind","key","locator":"notion-file:…"}}. 노션 S3 서명 URL은 1시간이면 만료되므로 원장에는
 *       위치만 있다. {@link BlobSource#open}이 불릴 때(전송 직전) 블록·속성을 다시 조회해 새 URL을 받는다 — 만료 403이면
 *       한 번 더 조회. 한 번만 받으려고 repeatable=false(엔진이 스풀하고 업로드는 스풀에서).</li>
 * </ul>
 * {@code open(Context)}는 네트워크를 타지 않는다(포트 계약) — 세션·다운로더 준비는 첫 바이트 읽기 때.
 */
@Configuration
public class NotionBlobSourceOpeners {

    public static final String EXPORT_ENTRY = "NOTION_EXPORT_ENTRY";
    public static final String FILE = "NOTION_FILE";

    @Bean
    BlobSourceOpener notionExportEntryOpener(NotionExportSessions sessions) {
        return new BlobSourceOpener() {
            @Override
            public String kind() {
                return EXPORT_ENTRY;
            }

            @Override
            public BlobSource open(Context context) {
                ZipEntryLocator locator;
                try {
                    locator = ZipEntryLocator.parse(context.locator().path("locator").asText(""));
                } catch (IllegalArgumentException exception) {
                    throw new MigrationStageException(BlobTransferPort.UNSUPPORTED, false, exception);
                }
                return new BlobSource() {
                    @Override
                    public InputStream open(long offset) throws IOException {
                        // 스트림이 살아 있는 동안 세션을 빌려 둔다 — 닫힐 때 반납(Codex 63: 쓰는 중인 아카이브 eviction)
                        NotionExportSessions.Lease lease = sessions.lease(context.jobId(), context.source());
                        NotionArchive archive = lease.session().archive();
                        InputStream input;
                        try {
                            input = new java.io.FilterInputStream(archive.open(locator)) {
                                @Override
                                public void close() throws IOException {
                                    try {
                                        super.close();
                                    } finally {
                                        lease.close();
                                    }
                                }
                            };
                        } catch (NotionExportException exception) {
                            lease.close();
                            throw NotionIssues.fromExport(exception);
                        } catch (IOException | RuntimeException exception) {
                            lease.close();
                            throw exception;
                        }
                        long remaining = offset;
                        while (remaining > 0) {
                            long skipped = input.skip(remaining);
                            if (skipped <= 0) {
                                input.close();
                                throw new IOException("entry shorter than offset");
                            }
                            remaining -= skipped;
                        }
                        return input;
                    }

                    @Override
                    public boolean repeatable() {
                        return true;
                    }

                    @Override
                    public Long size() {
                        return locator.size();
                    }
                };
            }
        };
    }

    @Bean
    BlobSourceOpener notionFileOpener(NotionApiClients clients, MigrationJobRepository jobs) {
        return new BlobSourceOpener() {
            @Override
            public String kind() {
                return FILE;
            }

            @Override
            public BlobSource open(Context context) {
                NotionFileLocator locator;
                try {
                    locator = NotionFileLocator.parse(context.locator().path("locator").asText(""));
                } catch (IllegalArgumentException exception) {
                    throw new MigrationStageException(BlobTransferPort.UNSUPPORTED, false, exception);
                }
                return new BlobSource() {
                    @Override
                    public InputStream open(long offset) {
                        var job = jobs.findById(context.jobId())
                                .orElseThrow(() -> MigrationStageException.permanent(NotionIssues.SOURCE_MISSING));
                        double budget = NotionApiClients.budget(job.getOptionsJson());
                        NotionFileDownloader downloader = clients.fileDownloader(context.source(),
                                job.getSourceInstanceId(), budget);
                        try {
                            return downloader.open(locator, offset).body();
                        } catch (NotionApiException exception) {
                            if ("external_file".equals(exception.notionCode())) {
                                throw new MigrationStageException("NOTION_EXTERNAL_FILE", false, exception);
                            }
                            throw NotionIssues.fromApi(exception, clients.limiter(),
                                    NotionApiClients.fileSourceRef(job.getSourceInstanceId()),
                                    NotionApiClients.FILE_BUDGET);
                        }
                    }

                    @Override
                    public boolean repeatable() {
                        return false;
                    }
                };
            }
        };
    }
}
