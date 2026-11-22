package com.platform.migrationservice.migration.confluence.archive.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;

/**
 * S3 Range 리더 공장 — 컨플루언스 아카이브와 노션 내보내기가 함께 쓴다.
 *
 * 접속값 우선순위: 잡의 비밀 JSON(`location.credentials` → `{"accessKeyId","secretAccessKey","region","endpoint"}`)
 * → env(`MIGRATION_S3_*`). path-style이 기본이다(MinIO·s3mock은 가상 호스트 방식을 못 쓴다).
 * 엔드포인트는 http/https만 받는다 — 잡을 만드는 사람은 전역 관리자이고, 엔진은 응답이 알려 주는 주소를 따라가지 않는다.
 */
@Component
public class S3RangeReaderFactory {

    private final String endpoint;
    private final String region;
    private final String accessKey;
    private final String secretKey;
    private final boolean pathStyle;
    private final ObjectMapper json = new ObjectMapper();

    public S3RangeReaderFactory(@Value("${platform.migration.s3.endpoint:}") String endpoint,
                                @Value("${platform.migration.s3.region:us-east-1}") String region,
                                @Value("${platform.migration.s3.access-key:}") String accessKey,
                                @Value("${platform.migration.s3.secret-key:}") String secretKey,
                                @Value("${platform.migration.s3.path-style:true}") boolean pathStyle) {
        this.endpoint = endpoint;
        this.region = region;
        this.accessKey = accessKey;
        this.secretKey = secretKey;
        this.pathStyle = pathStyle;
    }

    /**
     * @param uri        `s3://bucket/key`
     * @param secretJson 잡의 복호화된 비밀 JSON(없으면 null — env 값을 쓴다)
     */
    public RangeReader open(String uri, String secretJson) throws IOException {
        S3ArchiveLocation location = S3ArchiveLocation.parse(uri);
        String ep = endpoint;
        String rg = region;
        String ak = accessKey;
        String sk = secretKey;
        if (secretJson != null && !secretJson.isBlank()) {
            JsonNode node;
            try {
                node = json.readTree(secretJson);
            } catch (IOException e) {
                throw new IOException("S3 자격증명 형식이 올바르지 않습니다");
            }
            ep = text(node, "endpoint", ep);
            rg = text(node, "region", rg);
            ak = text(node, "accessKeyId", ak);
            sk = text(node, "secretAccessKey", sk);
        }
        return new S3RangeReader(client(ep, rg, ak, sk), true, location.bucket(), location.key());
    }

    /** 이 리졸버용 공장 함수(잡 비밀을 묶어 둔다). */
    public ArchiveSourceResolver.RangeReaderFactory bind(String secretJson) {
        return uri -> open(uri, secretJson);
    }

    private S3Client client(String ep, String rg, String ak, String sk) {
        var builder = S3Client.builder()
                .region(Region.of(rg == null || rg.isBlank() ? "us-east-1" : rg))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(pathStyle).build())
                .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofMinutes(2))
                        .apiCallAttemptTimeout(Duration.ofSeconds(60)))
                .credentialsProvider(credentials(ak, sk));
        if (ep != null && !ep.isBlank()) {
            URI uri = URI.create(ep);
            if (!"http".equals(uri.getScheme()) && !"https".equals(uri.getScheme())) {
                throw new IllegalArgumentException("S3 엔드포인트는 http 또는 https여야 합니다");
            }
            builder.endpointOverride(uri);
        }
        return builder.build();
    }

    private static AwsCredentialsProvider credentials(String ak, String sk) {
        if (ak == null || ak.isBlank() || sk == null || sk.isBlank()) {
            return AnonymousCredentialsProvider.create();
        }
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(ak, sk));
    }

    private static String text(JsonNode node, String field, String fallback) {
        String v = node.path(field).asText("");
        return v.isBlank() ? fallback : v;
    }
}
