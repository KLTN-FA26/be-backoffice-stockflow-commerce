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
}
