package com.platform.migrationservice.migration.secret;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

/**
 * 엔티티 필드는 평문, DB 컬럼은 암호문. Hibernate가 Spring 빈 컨테이너로 만들어 주므로 생성자 주입이 된다.
 * 키가 없는데 비밀을 쓰려 하면 예외다(평문 폴백 금지) — 잡 생성 서비스가 그보다 먼저 503으로 막는다.
 */
@Converter
public class SecretAttributeConverter implements AttributeConverter<String, String> {

    private final MigrationSecretCipher cipher;

    public SecretAttributeConverter(MigrationSecretCipher cipher) {
        this.cipher = cipher;
    }

    @Override
    public String convertToDatabaseColumn(String attribute) {
        return attribute == null ? null : cipher.encrypt(attribute);
    }

    @Override
    public String convertToEntityAttribute(String dbData) {
        return cipher.decrypt(dbData);
    }
}
