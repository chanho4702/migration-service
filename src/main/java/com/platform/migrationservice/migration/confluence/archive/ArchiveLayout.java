package com.platform.migrationservice.migration.confluence.archive;

import com.platform.migrationservice.migration.confluence.archive.source.ArchiveEntry;
import com.platform.migrationservice.migration.confluence.archive.source.ArchiveSource;

import java.io.InputStream;
import java.util.List;

/**
 * 아카이브 안에서 내보내기 루트를 찾는다. 루트 바로 아래, 또는 폴더 하나로 감싼 경우 그 폴더 아래.
 * 후보가 둘 이상이면 어느 것이 이관 대상인지 모르므로 거부한다.
 *
 * @param prefix     내보내기 루트 접두사(`""` 또는 `"backup-2026/"`)
 * @param descriptor 판독한 설명 파일
 * @param entities   entities.xml 엔트리
 */
public record ArchiveLayout(String prefix, ExportDescriptor descriptor, ArchiveEntry entities) {

    public static final String DESCRIPTOR = "exportDescriptor.properties";
    public static final String ENTITIES = "entities.xml";

    public static ArchiveLayout detect(ArchiveSource source) {
        List<String> descriptors = source.rootCandidates(DESCRIPTOR);
        if (descriptors.isEmpty()) {
            throw new ArchiveException(ArchiveCodes.DESCRIPTOR_MISSING, source.label());
        }
        if (descriptors.size() > 1) {
            throw new ArchiveException(ArchiveCodes.DESCRIPTOR_UNSUPPORTED,
                    "multiple export roots: " + descriptors.size());
        }
        String descriptorName = descriptors.get(0);
        String prefix = descriptorName.substring(0, descriptorName.length() - DESCRIPTOR.length());
        ArchiveEntry descriptorEntry = source.find(descriptorName)
                .orElseThrow(() -> new ArchiveException(ArchiveCodes.DESCRIPTOR_MISSING, descriptorName));
        ExportDescriptor descriptor;
        try (InputStream in = source.open(descriptorEntry)) {
            descriptor = ExportDescriptorReader.read(in);
        } catch (java.io.IOException e) {
            throw ArchiveException.io(descriptorName, e);
        }
        ArchiveEntry entities = source.find(prefix + ENTITIES)
                .orElseThrow(() -> new ArchiveException(ArchiveCodes.ENTITIES_MISSING, prefix + ENTITIES));
        return new ArchiveLayout(prefix, descriptor, entities);
    }

    public String path(String relative) {
        return prefix + relative;
    }
}
