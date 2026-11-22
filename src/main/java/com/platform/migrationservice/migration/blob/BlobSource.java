package com.platform.migrationservice.migration.blob;

import java.io.IOException;
import java.io.InputStream;

/**
 * 첨부 원본 바이트(W2 확장 지점). 공급자가 구현한다 — DC REST 다운로드, 아카이브 zip 엔트리, 노션 파일.
 *
 * <p>{@link #repeatable()}가 true면(파일·zip 엔트리·Range 지원 URL) 엔진이 같은 바이트를 여러 번 읽는다 —
 * 전체 sha256 1차 패스, 파트별 sha256, 파트 본문. false면(만료되는 URL·한 번만 읽히는 스트림) 엔진이 먼저
 * 스테이징에 스풀한다(E-2.12-2 ③). 어느 쪽이든 힙에 통째로 올리지 않는다.
 */
public interface BlobSource {

    /** offset 바이트부터 끝까지. 반복 불가 원본은 offset 0만 받는다. */
    InputStream open(long offset) throws IOException;

    boolean repeatable();

    /** 알면 크기(바이트), 모르면 null. */
    default Long size() {
        return null;
    }
}
