package com.platform.migrationservice.migration.secret;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

/**
 * 원본 자격증명 봉투 암호화(AES-256-GCM, 10_planner_spec C-8 / 감사 S-10).
 *
 * <p>키는 용도별 시크릿 {@code MIGRATION_SECRET_KEY}(N5 분리 원칙 — 다른 내부 토큰을 재사용하지 않는다).
 * 값은 임의 문자열이고 SHA-256으로 32바이트 키를 만든다. {@code 신,구} 쉼표 목록이면 첫 항목으로
 * 암호화하고 모든 항목으로 복호화를 시도한다(회전). 비어 있으면 {@link #isConfigured()}가 false이고,
 * 비밀이 든 잡 생성은 거부된다 — **평문 폴백이 없다**.
 *
 * <p>저장 형식: {@code enc:v1:<keyId 8hex>:<base64(iv12 || ciphertext+tag)>}. 접두사가 없는 값은
 * V3 이전의 평문 행이다 — 읽을 수는 있고, 기동 시 {@link SecretReencryptionRunner}가 한 번 암호화한다.
 */
@Component
public class MigrationSecretCipher {

    static final String PREFIX = "enc:v1:";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final List<Key> keys;
    private final SecureRandom random = new SecureRandom();

    public MigrationSecretCipher(@Value("${platform.migration.secret-key:}") String secretKeys) {
        List<Key> parsed = new ArrayList<>();
        if (secretKeys != null) {
            for (String raw : secretKeys.split(",")) {
                String trimmed = raw.trim();
                if (!trimmed.isEmpty()) {
                    parsed.add(Key.of(trimmed));
                }
            }
        }
        this.keys = List.copyOf(parsed);
    }

    public boolean isConfigured() {
        return !keys.isEmpty();
    }

    /** 지금 암호화에 쓰는 키의 식별자. 회전 판단(재암호화 대상 찾기)에 쓴다. */
    public String currentKeyId() {
        return isConfigured() ? keys.get(0).id() : null;
    }

    public boolean isCurrent(String stored) {
        return stored != null && isConfigured() && stored.startsWith(PREFIX + currentKeyId() + ":");
    }

    public static boolean isEncrypted(String stored) {
        return stored != null && stored.startsWith(PREFIX);
    }

    public String encrypt(String plaintext) {
        if (plaintext == null) {
            return null;
        }
        if (!isConfigured()) {
            throw new IllegalStateException("MIGRATION_SECRET_KEY is not configured");
        }
        Key key = keys.get(0);
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key.spec(), new GCMParameterSpec(TAG_BITS, iv));
            byte[] ct = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] envelope = ByteBuffer.allocate(iv.length + ct.length).put(iv).put(ct).array();
            return PREFIX + key.id() + ":" + Base64.getEncoder().encodeToString(envelope);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("secret encryption failed", e);
        }
    }

    /** 평문(옛 행)은 그대로 돌려준다. 키를 모르는 암호문은 예외 — 조용히 빈 값으로 바꾸지 않는다. */
    public String decrypt(String stored) {
        if (stored == null || !isEncrypted(stored)) {
            return stored;
        }
        String rest = stored.substring(PREFIX.length());
        int colon = rest.indexOf(':');
        if (colon <= 0) {
            throw new IllegalStateException("malformed migration secret");
        }
        String keyId = rest.substring(0, colon);
        byte[] envelope = Base64.getDecoder().decode(rest.substring(colon + 1));
        for (Key key : keys) {
            if (!key.id().equals(keyId)) {
                continue;
            }
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, key.spec(), new GCMParameterSpec(TAG_BITS, envelope, 0, IV_BYTES));
                byte[] pt = cipher.doFinal(envelope, IV_BYTES, envelope.length - IV_BYTES);
                return new String(pt, StandardCharsets.UTF_8);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("migration secret could not be decrypted", e);
            }
        }
        throw new IllegalStateException("migration secret was encrypted with an unknown key: " + keyId);
    }

    private record Key(String id, SecretKeySpec spec) {
        static Key of(String secret) {
            try {
                byte[] material = MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
                byte[] idHash = MessageDigest.getInstance("SHA-256").digest(material);
                return new Key(HexFormat.of().formatHex(idHash).substring(0, 8), new SecretKeySpec(material, "AES"));
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
