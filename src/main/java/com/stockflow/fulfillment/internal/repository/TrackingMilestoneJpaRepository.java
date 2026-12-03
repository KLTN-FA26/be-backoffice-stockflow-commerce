package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.TrackingMilestoneJpaEntity;

import java.util.List;
import java.util.UUID;

/** The journey of each vehicle as the warehouse manager recorded it (09 §4.5). */
public interface TrackingMilestoneJpaRepository extends BaseJpaRepository<TrackingMilestoneJpaEntity> {

    boolean existsByLoadIdAndMilestone(UUID loadId, String milestone);

    List<TrackingMilestoneJpaEntity> findByLoadIdOrderByCarrierReportedAtAsc(UUID loadId);
}
