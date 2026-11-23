package com.platform.migrationservice.migration;

import com.platform.migrationservice.migration.model.MigrationProvider;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 멱등 키는 헤더로 가므로 출력 가능한 ASCII·200자 이내여야 한다(E-2.0). */
class ImportKeysTest {

    @Test
    void ASCII_키는_그대로다() {
        assertThat(ImportKeys.attachment(MigrationProvider.CONFLUENCE_DC, "wiki.example.com", "dc-att:1:a.png@1"))
                .isEqualTo("confluence-dc:wiki.example.com:att:dc-att:1:a.png@1");
    }

    @Test
    void 한글_공백이_든_키는_접두를_남기고_해시로_접으며_결정적이다() {
        String key = ImportKeys.attachment(MigrationProvider.CONFLUENCE_DC, "wiki.example.com", "dc-att:1:구성 도.png@1");

        assertThat(key).startsWith("confluence-dc:wiki.example.com:att:h-").hasSize(
                "confluence-dc:wiki.example.com:att:h-".length() + 64);
        assertThat(ImportKeys.valid(key)).isTrue();
        assertThat(ImportKeys.attachment(MigrationProvider.CONFLUENCE_ARCHIVE, "wiki.example.com", "dc-att:1:구성 도.png@1"))
                .as("같은 계열은 같은 키").isEqualTo(key);
        assertThat(ImportKeys.attachment(MigrationProvider.CONFLUENCE_DC, "wiki.example.com", "dc-att:1:구성 도.png@2"))
                .isNotEqualTo(key);
    }

    @Test
    void 긴_키와_비ASCII_인스턴스도_언제나_유효하다() {
        assertThat(ImportKeys.valid(ImportKeys.page(MigrationProvider.NOTION, "ws", "x".repeat(400)))).isTrue();
        String odd = ImportKeys.page(MigrationProvider.NOTION, "작업공간", "p1");
        assertThat(ImportKeys.valid(odd)).isTrue();
        assertThat(odd).startsWith("h-");
        assertThat(ImportKeys.valid("a b")).isFalse();
        assertThat(ImportKeys.valid("x".repeat(201))).isFalse();
    }
}
