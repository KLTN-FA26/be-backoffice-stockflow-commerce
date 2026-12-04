package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.storage.FileCategory;
import com.stockflow.common.storage.StoredFileReferences;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * Fulfillment's answer to the orphaned-file sweep for proofs of delivery (3-6) and the evidence of outcomes corrected to
 * a failure (decision 2026-12-04), both kept as {@code documents}.
 */
@Component
class PodFileReferences implements StoredFileReferences {

    private final ShipmentPodFileJpaRepository files;
    private final DeliveryOutcomeCorrectionFileJpaRepository correctionFiles;

    PodFileReferences(ShipmentPodFileJpaRepository files, DeliveryOutcomeCorrectionFileJpaRepository correctionFiles) {
        this.files = files;
        this.correctionFiles = correctionFiles;
    }

    @Override
    public Set<FileCategory> categories() {
        return Set.of(FileCategory.DOCUMENT);
    }

    @Override
    public Set<String> referenced(FileCategory category, Collection<String> keys) {
        if (category != FileCategory.DOCUMENT || keys.isEmpty()) {
            return Set.of();
        }
        Set<String> kept = new HashSet<>(files.storageKeysIn(keys));
        kept.addAll(correctionFiles.storageKeysIn(keys));
        return kept;
    }
}
