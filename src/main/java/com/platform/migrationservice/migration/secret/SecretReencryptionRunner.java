package com.platform.migrationservice.migration.secret;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 기동 시 한 번: 평문(V3 이전) 행과 옛 키로 암호화된 행을 지금 키로 다시 암호화한다. 키가 없으면
 * 아무것도 하지 않고 경고만 남긴다 — 평문 행은 그대로 읽히지만, 새 비밀은 저장할 수 없다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SecretReencryptionRunner implements ApplicationRunner {

    private final JdbcTemplate jdbc;
    private final MigrationSecretCipher cipher;

    @Override
    public void run(ApplicationArguments args) {
        reencryptAll();
    }

    public int reencryptAll() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT job_id, auth_token FROM migration_source WHERE auth_token IS NOT NULL");
        if (!cipher.isConfigured()) {
            long plaintext = rows.stream().filter(r -> !MigrationSecretCipher.isEncrypted((String) r.get("auth_token"))).count();
            if (plaintext > 0) {
                // fail-closed(72 #3): 키 없이 평문 자격증명을 그대로 두면 워커가 평문을 계속 쓰고 DB·백업에 평문이 남는다.
                // 키를 넣고 다시 띄우면 기동 때 전부 암호화된다. 평문 행이 없으면(키 없는 설치) 그대로 뜬다.
                throw new IllegalStateException(("MIGRATION_SECRET_KEY가 비어 있는데 평문 원본 자격증명 %d건이 남아 있다 — "
                        + "키를 설정하고 다시 기동하라(기동 때 암호화된다). 이관 엔진을 멈춘다").formatted(plaintext));
            }
            if (!rows.isEmpty()) {
                log.warn("MIGRATION_SECRET_KEY가 비어 있다 — 암호화된 원본 자격증명 {}건을 읽을 수 없다. 새 잡은 비밀을 저장할 수 없다",
                        rows.size());
            }
            return 0;
        }
        int changed = 0;
        for (Map<String, Object> row : rows) {
            String stored = (String) row.get("auth_token");
            if (cipher.isCurrent(stored)) {
                continue;
            }
            try {
                String plain = cipher.decrypt(stored);
                jdbc.update("UPDATE migration_source SET auth_token = ?, updated_at = now() WHERE job_id = ?",
                        cipher.encrypt(plain), row.get("job_id"));
                changed++;
            } catch (RuntimeException e) {
                log.error("원본 자격증명을 다시 암호화하지 못했다(알 수 없는 키): job={}", row.get("job_id"));
            }
        }
        if (changed > 0) {
            log.info("원본 자격증명 {}건을 현재 키로 다시 암호화했다", changed);
        }
        return changed;
    }
}
