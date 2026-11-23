package com.platform.migrationservice.migration.confluence.archive;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.migrationservice.migration.confluence.archive.snapshot.ArchivePageBundle;
import com.platform.migrationservice.migration.confluence.archive.source.ArchiveSourceResolver;
import com.platform.migrationservice.migration.confluence.archive.source.RangeReader;
import com.platform.migrationservice.migration.confluence.archive.source.S3RangeReaderFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

import java.io.FileNotFoundException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;

import static com.platform.migrationservice.migration.confluence.archive.SyntheticConfluenceArchive.pageId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * W4 AC-4.2 — 같은 합성 아카이브를 S3(s3mock 컨테이너, path-style)에 두고 Range GET만으로 색인·조립·첨부 스트림을
 * 읽는다. zip 전체를 내려받지 않는다.
 */
@Testcontainers(disabledWithoutDocker = true)
class S3ArchiveSourceTest {

    private static final String BUCKET = "migration-archives";
    private static GenericContainer<?> s3mock;
    private static String endpoint;

    @TempDir
    Path tmp;

    @BeforeAll
    static void start() {
        s3mock = new GenericContainer<>("adobe/s3mock:5.1.0")
                .withExposedPorts(9090)
                .waitingFor(Wait.forHttp("/").forPort(9090).forStatusCodeMatching(code -> code < 500));
        s3mock.start();
        endpoint = "http://" + s3mock.getHost() + ":" + s3mock.getMappedPort(9090);
        try (S3Client client = client()) {
            client.createBucket(b -> b.bucket(BUCKET));
        }
    }

    @AfterAll
    static void stop() {
        if (s3mock != null) {
            s3mock.stop();
        }
    }

    private static S3Client client() {
        return S3Client.builder().endpointOverride(URI.create(endpoint)).region(Region.US_EAST_1)
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
    }

    private S3RangeReaderFactory factory() {
        return new S3RangeReaderFactory(endpoint, "us-east-1", "test", "test", true);
    }

    @Test
    void S3_아카이브를_Range로_색인하고_조립하며_첨부를_스트림으로_연다() throws Exception {
        SyntheticConfluenceArchive.Options o = new SyntheticConfluenceArchive.Options();
        o.pages = 15;
        Path zip = tmp.resolve("space.zip");
        SyntheticConfluenceArchive.write(zip, o);
        try (S3Client client = client()) {
            client.putObject(b -> b.bucket(BUCKET).key("backups/space.zip"), RequestBody.fromFile(zip));
        }
        Path mount = Files.createDirectories(tmp.resolve("mount"));
        ArchiveSourceResolver resolver = new ArchiveSourceResolver(mount, ArchiveLimits.defaults(),
                factory().bind(null));
        try (ConfluenceArchiveReader reader = ConfluenceArchiveReader.open(resolver, "s3://" + BUCKET + "/backups/space.zip",
                tmp.resolve("work"), ArchiveLimits.defaults(), new ObjectMapper(), ZoneOffset.UTC)) {
            assertThat(reader.descriptor().spaceKey()).isEqualTo("ENG");
            ArchivePageBundle bundle = reader.assemble(Long.toString(pageId(11)), 10, true);
            assertThat(bundle.snapshot().at("/content/title").asText()).isEqualTo("Page 11");
            assertThat(bundle.history()).hasSize(2);
            try (InputStream in = reader.openAttachment(reader.locate(bundle.attachments().get(0)))) {
                assertThat(in.readAllBytes()).isEqualTo(SyntheticConfluenceArchive.attachmentBytes(11, 2, o.attachmentBytes));
            }
        }
    }

    @Test
    void 읽는_도중_객체가_덮어쓰이면_섞어_읽지_않고_원본_변경으로_멈춘다() throws Exception {
        try (S3Client client = client()) {
            client.putObject(b -> b.bucket(BUCKET).key("moving.bin"), RequestBody.fromBytes(new byte[]{1, 2, 3, 4, 5, 6}));
        }
        try (RangeReader reader = factory().open("s3://" + BUCKET + "/moving.bin", null)) {
            assertThat(reader.length()).isEqualTo(6);
            assertThat(reader.versionTag()).isNotBlank();
            byte[] first = new byte[2];
            reader.readFully(0, first, 0, 2);
            assertThat(first).containsExactly(1, 2);
            try (S3Client client = client()) {
                client.putObject(b -> b.bucket(BUCKET).key("moving.bin"),
                        RequestBody.fromBytes(new byte[]{9, 9, 9, 9, 9, 9}));
            }
            assertThatThrownBy(() -> reader.readFully(2, new byte[2], 0, 2))
                    .isInstanceOf(ArchiveException.class)
                    .extracting("code").isEqualTo(ArchiveCodes.SOURCE_CHANGED);
        }
    }

    @Test
    void 잡_비밀_JSON이_env보다_우선하고_없는_키는_FileNotFound다() throws Exception {
        S3RangeReaderFactory wrongEnv = new S3RangeReaderFactory("http://127.0.0.1:1", "us-east-1", "x", "y", true);
        String secret = "{\"accessKeyId\":\"test\",\"secretAccessKey\":\"test\",\"region\":\"us-east-1\",\"endpoint\":\""
                + endpoint + "\"}";
        try (RangeReader reader = wrongEnv.open("s3://" + BUCKET + "/nope.zip", secret)) {
            assertThatThrownBy(reader::length).isInstanceOf(FileNotFoundException.class);
        }
        try (S3Client client = client()) {
            client.putObject(b -> b.bucket(BUCKET).key("small.bin"), RequestBody.fromBytes(new byte[]{1, 2, 3, 4, 5}));
        }
        try (RangeReader reader = wrongEnv.open("s3://" + BUCKET + "/small.bin", secret)) {
            assertThat(reader.length()).isEqualTo(5);
            byte[] buf = new byte[3];
            reader.readFully(1, buf, 0, 3);
            assertThat(buf).containsExactly(2, 3, 4);
            assertThat(reader.label()).isEqualTo("s3://" + BUCKET + "/small.bin").doesNotContain("test");
        }
    }
}
