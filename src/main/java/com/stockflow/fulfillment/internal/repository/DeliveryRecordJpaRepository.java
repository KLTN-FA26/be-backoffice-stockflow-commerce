package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.DeliveryRecordJpaEntity;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The delivery records (09 §4.3, BR-50): one per shipment, append-only. */
public interface DeliveryRecordJpaRepository extends BaseJpaRepository<DeliveryRecordJpaEntity> {

    Optional<DeliveryRecordJpaEntity> findByShipmentId(UUID shipmentId);

    List<DeliveryRecordJpaEntity> findByShipmentIdIn(Collection<UUID> shipmentIds);
}
