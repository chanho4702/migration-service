package com.platform.migrationservice.jira;

import com.platform.migrationservice.migration.secret.MigrationSecretCipher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.Map;

/** MIGRATION_SECRET_KEY를 "신,구"로 돌린 뒤 기동하면 저장된 Jira 토큰을 새 키로 다시 암호화한다(위키 이관 토큰과 같은 절차). */
@Component
@RequiredArgsConstructor
@Slf4j
class JiraTokenReencryption implements ApplicationRunner {

    private final JiraImportStore store;
    private final MigrationSecretCipher cipher;

    @Override
    public void run(ApplicationArguments args) {
        if (!cipher.isConfigured()) {
            return;
        }
        for (Map<String, Object> row : store.storedTokens()) {
            String stored = (String) row.get("auth_token");
            long id = ((Number) row.get("id")).longValue();
            if (cipher.isCurrent(stored)) {
                continue;
            }
            try {
                store.replaceToken(id, stored, cipher.encrypt(cipher.decrypt(stored)));
            } catch (RuntimeException e) {
                log.error("Jira 이관 토큰을 다시 암호화하지 못했다(알 수 없는 키): job={}", id);
            }
        }
    }
}
