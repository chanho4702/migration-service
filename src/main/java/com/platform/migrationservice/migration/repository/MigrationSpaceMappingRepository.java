package com.platform.migrationservice.migration.repository;

import com.platform.migrationservice.migration.model.MigrationSpaceMapping;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface MigrationSpaceMappingRepository extends JpaRepository<MigrationSpaceMapping, MigrationSpaceMapping.Key> {

    List<MigrationSpaceMapping> findByKeyJobIdOrderByKeySourceSpaceKeyAsc(Long jobId);
}
