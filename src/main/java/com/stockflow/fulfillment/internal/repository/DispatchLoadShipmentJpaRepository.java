package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.domain.PackageStatus;
import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.entity.DispatchLoadShipmentJpaEntity;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** Shipments on manifests (G4-2a). */
public interface DispatchLoadShipmentJpaRepository extends BaseJpaRepository<DispatchLoadShipmentJpaEntity> {

    List<DispatchLoadShipmentJpaEntity> findByLoadIdOrderByAddedAtAscIdAsc(UUID loadId);

    /** The open-or-dispatched manifests the shipments are on now (at most one each). */
    List<DispatchLoadShipmentJpaEntity> findByShipmentIdInAndActiveTrue(Collection<UUID> shipmentIds);

    /** Every manifest the shipments were ever on, taken off or not. */
    List<DispatchLoadShipmentJpaEntity> findByShipmentIdIn(Collection<UUID> shipmentIds);

    List<DispatchLoadShipmentJpaEntity> findByLoadIdInAndActiveTrue(Collection<UUID> loadIds);

    /**
     * The orders on each of these loads' manifests (one query for a whole page of the load list): one row per load and
     * order, from the shipments that are on the manifest now (the member is active) and not cancelled. An order on two
     * shipments of one load is one row. The order number is the one the order's pick carries (the same source as the
     * manifest's shipments), read in the fulfillment schema so no other module is joined; null only for a shipment with
     * no pick, which no flow produces.
     */
    default List<LoadOrder> findOrdersOnLoads(Collection<UUID> loadIds) {
        return findOrdersOnLoads(loadIds, ShipmentStatus.CANCELLED);
    }

    @Query("select distinct m.loadId as loadId, s.orderId as orderId, "
            + "(select min(p.orderNumber) from PickJpaEntity p where p.orderId = s.orderId) as orderNumber "
            + "from DispatchLoadShipmentJpaEntity m, ShipmentJpaEntity s "
            + "where m.loadId in :loadIds and m.active = true and s.id = m.shipmentId and s.status <> :cancelled")
    List<LoadOrder> findOrdersOnLoads(@Param("loadIds") Collection<UUID> loadIds,
                                      @Param("cancelled") ShipmentStatus cancelled);

    /**
     * The parcels each of these loads carries (one query for a whole page of the load list): the shipping parcels of the
     * shipments on the manifest now (the member is active), and - for a vehicle of a load plan - only those the plan
     * placed on that vehicle. The same rule as the load detail's {@code expectedPackageCount}. A load with no parcel is
     * absent from the result.
     */
    default List<LoadParcelCount> countParcelsOnLoads(Collection<UUID> loadIds) {
        return countParcelsOnLoads(loadIds, List.of(PackageStatus.SEALED, PackageStatus.LABELED));
    }

    @Query("select m.loadId as loadId, count(p.id) as parcels "
            + "from DispatchLoadShipmentJpaEntity m "
            + "join DispatchLoadJpaEntity l on l.id = m.loadId "
            + "join PackageJpaEntity p on p.shipmentId = m.shipmentId "
            + "left join LoadPlacementJpaEntity lp on lp.loadPlanVehicleId = l.loadPlanVehicleId "
            + "and lp.packageId = p.id "
            + "where m.loadId in :loadIds and m.active = true and p.status in :shipping "
            + "and (l.loadPlanVehicleId is null or lp.id is not null) group by m.loadId")
    List<LoadParcelCount> countParcelsOnLoads(@Param("loadIds") Collection<UUID> loadIds,
                                              @Param("shipping") Collection<PackageStatus> shipping);

    /** The parcels on one load's manifest, read without the entities. */
    interface LoadParcelCount {
        UUID getLoadId();

        long getParcels();
    }

    /** An order on a load's manifest, read without the entities. */
    interface LoadOrder {
        UUID getLoadId();

        UUID getOrderId();

        String getOrderNumber();
    }
}
