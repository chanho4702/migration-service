package com.platform.migrationservice.migration.confluence.dc;

import com.fasterxml.jackson.databind.JsonNode;
import com.platform.migrationservice.migration.blob.BlobSource;
import com.platform.migrationservice.migration.blob.BlobSourceOpener;
import com.platform.migrationservice.migration.confluence.handler.ConfluenceDcIssues;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.worker.MigrationStageException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.io.InputStream;

/**
 * DC REST 첨부 다운로드 전략. locator = {@code {"provider":"CONFLUENCE_DC","pageId","filename","version"}}
 * (MEDIA_COPY가 등록). 한 번만 읽히는 HTTP 스트림이라 엔진이 스풀한다. 주소는 설정된 base + 고정 경로로만
 * 만든다(SSRF — {@link ConfluenceDcClient#openAttachment}).
 */
@Component
@RequiredArgsConstructor
public class DcBlobSourceOpener implements BlobSourceOpener {

    public static final String KIND = "CONFLUENCE_DC";

    private final ConfluenceDcClient client;

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public BlobSource open(Context context) {
        JsonNode locator = context.locator();
        String pageId = locator.path("pageId").asText("");
        String filename = locator.path("filename").asText("");
        int version = locator.path("version").asInt(0);
        if (pageId.isBlank() || filename.isBlank()) {
            throw MigrationStageException.permanent(com.platform.migrationservice.migration.blob.BlobTransferPort.UNSUPPORTED);
        }
        MigrationSource source = context.source();
        if (source == null || source.getAuthToken() == null) {
            throw MigrationStageException.permanent(ConfluenceDcIssues.SOURCE_MISSING);
        }
        ConfluenceDcCredentials credentials = new ConfluenceDcCredentials(source.getBaseUrl(), source.getSpaceKey(),
                source.getAuthToken());
        return new BlobSource() {
            @Override
            public InputStream open(long offset) {
                return client.openAttachment(credentials, pageId, filename, version);
            }

            @Override
            public boolean repeatable() {
                return false;
            }
        };
    }
}
