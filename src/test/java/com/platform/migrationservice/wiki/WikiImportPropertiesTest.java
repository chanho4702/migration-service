package com.platform.migrationservice.wiki;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** presigned 대상은 운영자가 정한 origin과 scheme·host·port가 정확히 같아야 한다(63 P1 — 접두 비교 금지). */
class WikiImportPropertiesTest {

    private static WikiImportProperties props(String origins) {
        return new WikiImportProperties(URI.create("http://wiki:9110"), "t", Duration.ofSeconds(1), Duration.ofSeconds(1),
                origins);
    }

    @Test
    void 정확히_같은_origin만_허용한다() {
        WikiImportProperties p = props("https://store.example, http://minio:9000");

        assertThat(p.presignAllowed("https://store.example/bucket/key?X-Amz-Signature=1")).isTrue();
        assertThat(p.presignAllowed("https://STORE.example:443/bucket")).isTrue();
        assertThat(p.presignAllowed("http://minio:9000/b/k")).isTrue();
        // 접두만 같은 남의 호스트·다른 포트·스킴·사용자 정보는 거부
        assertThat(p.presignAllowed("https://store.example.attacker/bucket")).isFalse();
        assertThat(p.presignAllowed("https://store.example:8443/bucket")).isFalse();
        assertThat(p.presignAllowed("http://store.example/bucket")).isFalse();
        assertThat(p.presignAllowed("https://user@store.example/bucket")).isFalse();
        assertThat(p.presignAllowed("ftp://minio:9000/b")).isFalse();
    }

    @Test
    void 비어_있으면_presigned를_쓰지_않는다() {
        assertThat(props("").presignAllowed("https://store.example/b")).isFalse();
        assertThat(props(null).presignAllowed("https://store.example/b")).isFalse();
    }
}
