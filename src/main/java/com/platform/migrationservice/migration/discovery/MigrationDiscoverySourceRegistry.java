package com.platform.migrationservice.migration.discovery;

import com.platform.migrationservice.migration.model.MigrationProvider;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 공급자 → 발견기. 같은 공급자가 둘이면 기동 시 실패한다. */
@Component
public class MigrationDiscoverySourceRegistry {

    private final Map<MigrationProvider, MigrationDiscoverySource> sources = new EnumMap<>(MigrationProvider.class);

    public MigrationDiscoverySourceRegistry(List<MigrationDiscoverySource> registered) {
        for (MigrationDiscoverySource source : registered) {
            if (sources.put(source.provider(), source) != null) {
                throw new IllegalStateException("Duplicate discovery source for " + source.provider());
            }
        }
    }

    public Optional<MigrationDiscoverySource> find(MigrationProvider provider) {
        return Optional.ofNullable(sources.get(provider));
    }
}
