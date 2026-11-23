package com.platform.migrationservice.migration.confluence.archive.source;

import java.io.IOException;

/**
 * 원격 객체의 바이트 구간 읽기(S3 `GET` + `Range: bytes=a-b`). zip 랜덤 접근을 원격 객체 위에
 * 올리기 위한 포트다 — {@link RangeSeekableByteChannel}이 블록 캐시를 얹어 {@code SeekableByteChannel}로 만든다.
 *
 * 구현 지침(S3): 엔드포인트·버킷은 잡 설정에서만 오고(응답이 알려 준 URL·리다이렉트를 따라가지 않는다 —
 * 서비스 SSRF 규칙), 자격증명은 로그에 남기지 않으며, 일시 오류(5xx·연결 실패·SlowDown)는 IOException으로
 * 올려 상위가 재시도 가능 실패로 처리하게 한다. 이 서비스에는 아직 AWS SDK가 없어 구현체는 W4 후속
 * (MinIO Testcontainers AC-4.2)에서 붙인다.
 */
public interface RangeReader extends AutoCloseable {

    /** 객체 전체 크기(HEAD의 Content-Length). */
    long length() throws IOException;

    /** position부터 len 바이트를 정확히 채운다. 끝을 넘으면 IOException. */
    void readFully(long position, byte[] target, int offset, int len) throws IOException;

    /**
     * 객체 버전 지문(S3는 ETag). 크기와 함께 색인 재빌드 판단에 쓴다. 모르면 null.
     * {@link #length()}를 먼저 부른 뒤에 값이 있다.
     */
    default String versionTag() {
        return null;
    }

    /** 로그용 이름(`s3://bucket/key`). 서명·자격증명을 담지 않는다. */
    String label();

    @Override
    default void close() throws IOException {
    }
}
