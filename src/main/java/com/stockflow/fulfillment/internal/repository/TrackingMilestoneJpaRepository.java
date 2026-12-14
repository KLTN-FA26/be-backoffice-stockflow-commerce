package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.TrackingMilestoneJpaEntity;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** The journey of each trip (09 §4.5, BR-51): the driver's milestones, and the ones typed before. */
public interface TrackingMilestoneJpaRepository extends BaseJpaRepository<TrackingMilestoneJpaEntity> {

    /** A trip's journey in the order it was recorded. */
    List<TrackingMilestoneJpaEntity> findByLoadIdOrderByRecordedAtAscIdAsc(UUID loadId);

    /** The journeys of several trips at once (a list, the customer's vehicles), each in the order recorded. */
    List<TrackingMilestoneJpaEntity> findByLoadIdInOrderByRecordedAtAscIdAsc(Collection<UUID> loadIds);

    /** The ARRIVED milestones of these shipments, on whichever trip (once per shipment, uk_tracking_milestone_arrived). */
    List<TrackingMilestoneJpaEntity> findByShipmentIdInAndMilestone(Collection<UUID> shipmentIds, String milestone);
}
