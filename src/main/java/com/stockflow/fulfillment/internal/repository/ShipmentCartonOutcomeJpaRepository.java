package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.ShipmentCartonOutcomeJpaEntity;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** What became of each carton at the delivery point (09 §4.3 steps 2, 4, 5); the current rows are not superseded. */
public interface ShipmentCartonOutcomeJpaRepository extends BaseJpaRepository<ShipmentCartonOutcomeJpaEntity> {

    /** The current outcome of each carton of these shipments. */
    List<ShipmentCartonOutcomeJpaEntity> findByShipmentIdInAndSupersededAtIsNull(Collection<UUID> shipmentIds);

    /** Every carton row of the shipment - in force and superseded - oldest first (P6: the history of its cartons). */
    List<ShipmentCartonOutcomeJpaEntity> findByShipmentIdOrderByRecordedAtAscIdAsc(UUID shipmentId);
}
