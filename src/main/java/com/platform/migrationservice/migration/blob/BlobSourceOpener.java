package com.platform.migrationservice.migration.blob;

import com.fasterxml.jackson.databind.JsonNode;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;

/**
 * blob 원장 locator를 원본 바이트로 여는 전략(W2 통합 포트의 유일한 공급자별 차이).
 *
 * <p>네 가지가 예정돼 있다 — DC REST(main, {@code confluence.dc.DcBlobSourceOpener}), 아카이브 zip 엔트리(BE3),
 * S3 객체, 노션 파일(BE4). 노션처럼 만료되는 URL은 locator에 넣지 않고 {@link #open}에서 그때 다시 받는다 —
 * open은 전송 직전에 불리고, 반복 읽기가 안 되는 원본({@link BlobSource#repeatable()} false)은 엔진이 스풀한다.
 *
 * <p>선택: locator JSON의 {@code "kind"}(없으면 {@code "provider"}, 그것도 없으면 잡 공급자 이름)가 {@link #kind()}와
 * 같은 전략. 같은 kind를 둘이 주장하면 기동이 실패한다.
 */
public interface BlobSourceOpener {

    /** 이 전략이 여는 locator 종류(예: {@code CONFLUENCE_DC}, {@code CONFLUENCE_ARCHIVE}, {@code S3}, {@code NOTION_FILE}). */
    String kind();

    /**
     * 원본 핸들을 만든다. <b>여기서 네트워크를 타지 않는다</b> — 엔진은 스풀이 남아 있으면 바이트를 읽지 않으므로,
     * 원본 호출(노션 URL 재발급·DC 다운로드·S3 GET)은 반환한 {@link BlobSource#open(long)} 안에서 한다.
     * 실제 읽기에서 원본에 닿지 못하면 {@code MigrationStageException.retryable/throttled}, 없어졌거나 권한이 없으면
     * {@code permanent} — 엔진이 그 첨부만 데드레터로 보낸다. locator가 깨졌으면 여기서 {@code permanent}.
     */
    BlobSource open(Context context);

    /**
     * @param source  잡의 원본 정보(복호화된 자격증명 포함, 없을 수 있음 — 아카이브)
     * @param locator 원장에 담긴 locator(JSON)
     */
    record Context(long jobId, MigrationProvider provider, BlobLedger.BlobRow row, JsonNode locator,
                   MigrationSource source) {
    }
}
