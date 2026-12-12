package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.DeliveryPhotoJpaEntity;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The photos of delivery records, refused cartons and transport incidents (09 §4.3, BR-28, BR-52, BR-53). */
public interface DeliveryPhotoJpaRepository extends BaseJpaRepository<DeliveryPhotoJpaEntity> {

    List<DeliveryPhotoJpaEntity> findByDeliveryRecordIdOrderByUploadedAtAscIdAsc(UUID deliveryRecordId);

    List<DeliveryPhotoJpaEntity> findByCartonOutcomeIdInOrderByUploadedAtAscIdAsc(Collection<UUID> cartonOutcomeIds);

    List<DeliveryPhotoJpaEntity> findByIncidentIdInOrderByUploadedAtAscIdAsc(Collection<UUID> incidentIds);

    Optional<DeliveryPhotoJpaEntity> findFirstByStorageKey(String storageKey);
}
