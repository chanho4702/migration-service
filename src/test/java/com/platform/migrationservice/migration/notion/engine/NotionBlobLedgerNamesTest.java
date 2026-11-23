package com.platform.migrationservice.migration.notion.engine;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class NotionBlobLedgerNamesTest {

    @Test
    void 한_문서_안의_같은_파일명은_확장자_앞에_안정적인_구분자를_붙인다() {
        // Codex 65 P1 — 본문 참조·업로드 대조가 파일명 기준이라 이름이 겹치면 뒤 파일이 앞 파일 자리를 덮는다
        Set<String> used = new HashSet<>();
        assertThat(NotionBlobLedger.uniqueName(used, "image.png", "aaaa1111")).isEqualTo("image.png");
        assertThat(NotionBlobLedger.uniqueName(used, "Image.PNG", "bbbb2222")).isEqualTo("Image-bbbb2222.PNG");
        assertThat(NotionBlobLedger.uniqueName(used, "image.png", "bbbb2222")).isEqualTo("image-bbbb2222-2.png");
        assertThat(NotionBlobLedger.uniqueName(used, "README", "cccc3333")).isEqualTo("README");
        assertThat(NotionBlobLedger.uniqueName(used, "README", "cccc3333")).isEqualTo("README-cccc3333");

        // 재실행해도 같은 입력 순서면 같은 이름이다
        Set<String> again = new HashSet<>();
        assertThat(NotionBlobLedger.uniqueName(again, "image.png", "aaaa1111")).isEqualTo("image.png");
        assertThat(NotionBlobLedger.uniqueName(again, "Image.PNG", "bbbb2222")).isEqualTo("Image-bbbb2222.PNG");
    }
}
