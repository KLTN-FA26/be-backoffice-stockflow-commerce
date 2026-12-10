package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.VehicleChangeJpaEntity;
import java.util.List;
import java.util.UUID;

/** The change log of the vehicles (kltn-docs 09 BR-48): written once, read newest first. */
public interface VehicleChangeJpaRepository extends BaseJpaRepository<VehicleChangeJpaEntity> {

    List<VehicleChangeJpaEntity> findByVehicleIdOrderByCreatedAtDescIdDesc(UUID vehicleId);
}
