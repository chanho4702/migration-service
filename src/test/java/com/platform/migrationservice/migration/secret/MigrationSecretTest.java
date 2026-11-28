package com.platform.migrationservice.migration.secret;

import com.platform.migrationservice.migration.model.MigrationJob;
import com.platform.migrationservice.migration.model.MigrationJobMode;
import com.platform.migrationservice.migration.model.MigrationProvider;
import com.platform.migrationservice.migration.model.MigrationSource;
import com.platform.migrationservice.migration.repository.MigrationJobRepository;
import com.platform.migrationservice.migration.repository.MigrationSourceRepository;
import com.platform.migrationservice.support.TestLedger;
import com.platform.migrationservice.wiki.WikiImportTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** W1 C-8 / S-10 — 원본 자격증명은 DB에 암호문으로만, 옛 평문 행은 기동 시 한 번 재암호화, 회전 지원. */
@SpringBootTest
@ActiveProfiles("test")
class MigrationSecretTest extends WikiImportTestSupport {

    @Autowired JdbcTemplate jdbc;
    @Autowired MigrationJobRepository jobs;
    @Autowired MigrationSourceRepository sources;
    @Autowired MigrationSecretCipher cipher;
    @Autowired SecretReencryptionRunner reencryption;

    @BeforeEach
    void clean() {
        TestLedger.reset(jdbc);
    }

    @Test
    void 토큰은_DB에_암호문으로_저장되고_엔티티로는_평문이_읽힌다() {
        MigrationJob job = job();
        sources.saveAndFlush(MigrationSource.of(job.getId(), "https://wiki.example.com", "ENG", "pat-secret-123"));

        String raw = jdbc.queryForObject("SELECT auth_token FROM migration_source WHERE job_id = ?", String.class,
                job.getId());
        assertThat(raw).startsWith("enc:v1:").doesNotContain("pat-secret-123");
        assertThat(sources.findById(job.getId()).orElseThrow().getAuthToken()).isEqualTo("pat-secret-123");
    }

    @Test
    void 키_없이_평문_자격증명이_남아_있으면_기동을_멈추고_평문이_없으면_그대로_뜬다() {
        MigrationJob job = job();
        sources.saveAndFlush(MigrationSource.of(job.getId(), "https://wiki.example.com", "ENG", "placeholder"));
        SecretReencryptionRunner keyless = new SecretReencryptionRunner(jdbc, new MigrationSecretCipher(""));
        // 암호문만 있으면 키가 없어도 뜬다(읽지 못할 뿐 평문이 새지 않는다).
        assertThat(keyless.reencryptAll()).isZero();

        jdbc.update("UPDATE migration_source SET auth_token = 'legacy-plain' WHERE job_id = ?", job.getId());
        org.assertj.core.api.Assertions.assertThatThrownBy(keyless::reencryptAll)
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("MIGRATION_SECRET_KEY");
        jdbc.update("DELETE FROM migration_source WHERE job_id = ?", job.getId());
    }

    @Test
    void 옛_평문_행은_재암호화되고_파기하면_비밀이_사라진다() {
        MigrationJob job = job();
        sources.saveAndFlush(MigrationSource.of(job.getId(), "https://wiki.example.com", "ENG", "placeholder"));
        jdbc.update("UPDATE migration_source SET auth_token = 'legacy-plain' WHERE job_id = ?", job.getId());

        assertThat(reencryption.reencryptAll()).isEqualTo(1);

        String raw = jdbc.queryForObject("SELECT auth_token FROM migration_source WHERE job_id = ?", String.class,
                job.getId());
        assertThat(cipher.isCurrent(raw)).isTrue();
        assertThat(cipher.decrypt(raw)).isEqualTo("legacy-plain");
        assertThat(reencryption.reencryptAll()).isZero();

        MigrationSource source = sources.findById(job.getId()).orElseThrow();
        assertThat(source.forgetCredentials(Instant.now())).isTrue();
        sources.saveAndFlush(source);
        assertThat(jdbc.queryForObject("SELECT auth_token FROM migration_source WHERE job_id = ?", String.class,
                job.getId())).isNull();
    }

    @Test
    void 키를_회전하면_새_키로_암호화하고_옛_키로도_풀린다() {
        MigrationSecretCipher old = new MigrationSecretCipher("old-key-material-0123456789");
        MigrationSecretCipher rotated = new MigrationSecretCipher("new-key-material-0123456789,old-key-material-0123456789");
        String byOld = old.encrypt("token");

        assertThat(rotated.decrypt(byOld)).isEqualTo("token");
        assertThat(rotated.isCurrent(byOld)).isFalse();
        assertThat(rotated.isCurrent(rotated.encrypt("token"))).isTrue();
        assertThatThrownBy(() -> new MigrationSecretCipher("other-key-0123456789").decrypt(byOld))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new MigrationSecretCipher("").encrypt("x")).isInstanceOf(IllegalStateException.class);
    }

    private MigrationJob job() {
        return jobs.save(MigrationJob.create(MigrationProvider.CONFLUENCE_DC, "wiki.example.com", 1L, 1L,
                MigrationJobMode.IMPORT));
    }
}
