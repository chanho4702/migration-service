package com.platform.migrationservice.migration.confluence.archive.source;

import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;

/**
 * S3 객체 하나에 대한 {@link RangeReader} — `HeadObject`로 크기를, `GetObject` + `Range: bytes=a-b`로 구간을 읽는다.
 *
 * - 엔드포인트·버킷·키는 잡 설정(또는 env)에서만 온다. 응답이 알려 주는 주소나 리다이렉트를 따라가지 않는다(SSRF 규칙).
 * - 오류는 IOException으로 올린다. 없는 키(404)는 {@link FileNotFoundException}(재시도해도 같다),
 *   그 밖(5xx·SlowDown·연결 실패)은 일반 IOException — 상위가 재시도 가능 실패로 다룬다.
 * - 자격증명·서명 URL은 {@link #label()}이나 예외 메시지에 넣지 않는다.
 * - 클라이언트는 이 리더가 소유하면 닫고({@code ownsClient}), 공유 클라이언트면 닫지 않는다.
 */
public final class S3RangeReader implements RangeReader {

    private final S3Client client;
    private final boolean ownsClient;
    private final String bucket;
    private final String key;
    private long length = -1;
    private String etag;

    public S3RangeReader(S3Client client, boolean ownsClient, String bucket, String key) {
        this.client = client;
        this.ownsClient = ownsClient;
        this.bucket = bucket;
        this.key = key;
    }

    @Override
    public synchronized long length() throws IOException {
        if (length < 0) {
            try {
                var head = client.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build());
                length = head.contentLength();
                etag = head.eTag();
            } catch (NoSuchKeyException e) {
                throw new FileNotFoundException(label());
            } catch (S3Exception e) {
                if (e.statusCode() == 404) {
                    throw new FileNotFoundException(label());
                }
                throw new IOException("S3 HEAD 실패(" + e.statusCode() + "): " + label());
            } catch (SdkException e) {
                throw new IOException("S3 HEAD 실패: " + label(), e);
            }
        }
        return length;
    }

    /** HEAD의 ETag(따옴표 포함 원문). {@link #length()} 뒤에 값이 있다. */
    @Override
    public synchronized String versionTag() {
        return etag;
    }

    @Override
    public void readFully(long position, byte[] target, int offset, int len) throws IOException {
        if (len == 0) {
            return;
        }
        if (position < 0 || position + len > length()) {
            throw new IOException("S3 구간이 객체 밖입니다: " + label());
        }
        // HEAD 때의 ETag로 고정한다 — 그 사이 객체가 덮어쓰여도 옛 블록과 새 블록을 섞어 읽지 않는다(리뷰 63 P2).
        GetObjectRequest.Builder builder = GetObjectRequest.builder().bucket(bucket).key(key)
                .range("bytes=" + position + "-" + (position + len - 1));
        String tag = versionTag();
        if (tag != null && !tag.isBlank()) {
            builder.ifMatch(tag);
        }
        GetObjectRequest request = builder.build();
        try (ResponseInputStream<GetObjectResponse> in = client.getObject(request)) {
            readExactly(in, target, offset, len);
        } catch (NoSuchKeyException e) {
            throw new FileNotFoundException(label());
        } catch (S3Exception e) {
            if (e.statusCode() == 412) {
                throw new com.platform.migrationservice.migration.confluence.archive.ArchiveException(
                        com.platform.migrationservice.migration.confluence.archive.ArchiveCodes.SOURCE_CHANGED, label());
            }
            throw new IOException("S3 GET 실패(" + e.statusCode() + "): " + label());
        } catch (SdkException e) {
            throw new IOException("S3 GET 실패: " + label(), e);
        }
    }

    private void readExactly(InputStream in, byte[] target, int offset, int len) throws IOException {
        int done = 0;
        while (done < len) {
            int n = in.read(target, offset + done, len - done);
            if (n < 0) {
                throw new IOException("S3 응답이 요청 구간보다 짧습니다: " + label());
            }
            done += n;
        }
    }

    @Override
    public String label() {
        return "s3://" + bucket + "/" + key;
    }

    @Override
    public void close() {
        if (ownsClient) {
            client.close();
        }
    }
}
