package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.VehicleJpaEntity;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** The company's vehicles by warehouse (kltn-docs 09 BR-48). */
public interface VehicleJpaRepository extends BaseJpaRepository<VehicleJpaEntity> {

    /** One count of the fleet: vehicles of a type at a warehouse in a status. */
    interface FleetCount {
        UUID getWarehouseId();

        UUID getVehicleTypeId();

        String getStatus();

        long getVehicles();
    }

    Optional<VehicleJpaEntity> findByPlateKey(String plateKey);

    /** The AVAILABLE vehicles of each type at one warehouse (BR-12). */
    @Query("select v.warehouseId as warehouseId, v.vehicleTypeId as vehicleTypeId, v.status as status, "
            + "count(v) as vehicles from VehicleJpaEntity v where v.status = 'AVAILABLE' and v.warehouseId = :warehouseId "
            + "group by v.warehouseId, v.vehicleTypeId, v.status")
    List<FleetCount> availableAt(@Param("warehouseId") UUID warehouseId);

    /** The AVAILABLE vehicles of each type at every warehouse, for an estimate that has none. */
    @Query("select v.warehouseId as warehouseId, v.vehicleTypeId as vehicleTypeId, v.status as status, "
            + "count(v) as vehicles from VehicleJpaEntity v where v.status = 'AVAILABLE' "
            + "group by v.warehouseId, v.vehicleTypeId, v.status")
    List<FleetCount> availableEverywhere();

    /** The whole fleet counted by warehouse, type and status, limited to {@code warehouseIds}. */
    @Query("select v.warehouseId as warehouseId, v.vehicleTypeId as vehicleTypeId, v.status as status, "
            + "count(v) as vehicles from VehicleJpaEntity v where v.warehouseId in :warehouseIds "
            + "group by v.warehouseId, v.vehicleTypeId, v.status")
    List<FleetCount> countIn(@Param("warehouseIds") Collection<UUID> warehouseIds);

    /** The whole fleet counted by warehouse, type and status. */
    @Query("select v.warehouseId as warehouseId, v.vehicleTypeId as vehicleTypeId, v.status as status, "
            + "count(v) as vehicles from VehicleJpaEntity v group by v.warehouseId, v.vehicleTypeId, v.status")
    List<FleetCount> countAll();

    /** The vehicles of a type at a warehouse in a status, by plate: the candidates of a trip's assignment (09 BR-42). */
    List<VehicleJpaEntity> findByWarehouseIdAndVehicleTypeIdAndStatusOrderByPlateAsc(UUID warehouseId, UUID vehicleTypeId,
                                                                                    String status);
}
