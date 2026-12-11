package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.DriverProfileChangeJpaEntity;
import java.util.List;
import java.util.UUID;

/** The change log of the driver profiles (kltn-docs 09 BR-48): written once, read newest first. */
public interface DriverProfileChangeJpaRepository extends BaseJpaRepository<DriverProfileChangeJpaEntity> {

    List<DriverProfileChangeJpaEntity> findByDriverProfileIdOrderByCreatedAtDescIdDesc(UUID driverProfileId);
}
