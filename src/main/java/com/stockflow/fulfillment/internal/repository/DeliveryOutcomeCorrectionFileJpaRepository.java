package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.DeliveryOutcomeCorrectionFileJpaEntity;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Evidence kept with outcomes corrected to a failure (09 §4.3 step 5, decision 2026-12-04). */
public interface DeliveryOutcomeCorrectionFileJpaRepository
        extends BaseJpaRepository<DeliveryOutcomeCorrectionFileJpaEntity> {

    List<DeliveryOutcomeCorrectionFileJpaEntity> findByCorrectionIdInOrderByUploadedAtAscIdAsc(
            Collection<UUID> correctionIds);

    Optional<DeliveryOutcomeCorrectionFileJpaEntity> findByIdAndCorrectionId(UUID id, UUID correctionId);

    Optional<DeliveryOutcomeCorrectionFileJpaEntity> findFirstByStorageKey(String storageKey);

    /** Those of {@code keys} a correction keeps (the orphaned-file sweep). */
    @Query("select f.storageKey from DeliveryOutcomeCorrectionFileJpaEntity f where f.storageKey in :keys")
    List<String> storageKeysIn(@Param("keys") Collection<String> keys);
}
