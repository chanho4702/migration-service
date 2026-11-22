package com.platform.migrationservice.migration.confluence.archive;

import java.util.Map;

/**
 * `exportDescriptor.properties` 판독 결과.
 *
 * @param scope           스페이스 내보내기인가 사이트 전체인가
 * @param origin          설치형(Server/DC)인가 Cloud 백업인가
 * @param spaceKey        스페이스 내보내기의 스페이스 키(사이트이거나 여러 스페이스면 null)
 * @param spaceKeys       내보낸 스페이스 키 목록(`spaceKey` 또는 새 형식 `spaceKeys`, 사이트면 빈 목록)
 * @param versionNumber   내보낸 컨플루언스 버전 문자열(`createdByVersionNumber`, 예: 8.5.4). Cloud는 의미 없는 값일 수 있다
 * @param buildNumber     내보낸 쪽 빌드 번호(`createdByBuildNumber` 우선, 없으면 `buildNumber`)
 * @param backupAttachments 첨부 바이트를 함께 내보냈는가(false면 첨부는 메타데이터만 있다)
 * @param raw             원본 키·값 전부(지문·진단용, 비밀값 없음)
 */
public record ExportDescriptor(Scope scope, Origin origin, String spaceKey, java.util.List<String> spaceKeys,
                               String versionNumber,
                               long buildNumber, boolean backupAttachments, Map<String, String> raw) {

    public enum Scope { SPACE, SITE }

    public enum Origin { SERVER, CLOUD }

    public boolean cloud() {
        return origin == Origin.CLOUD;
    }
}
