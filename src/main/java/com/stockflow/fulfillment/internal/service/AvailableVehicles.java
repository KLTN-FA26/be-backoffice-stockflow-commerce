package com.stockflow.fulfillment.internal.service;

import com.stockflow.fulfillment.internal.repository.VehicleJpaRepository;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * How many vehicles of each type a load plan may use (kltn-docs 09 BR-12, as changed by XR-1 on 10/12/2026): the
 * AVAILABLE vehicles of that type at the plan's warehouse. It replaces the typed {@code vehicle_type.available_count},
 * which is kept unwritten as history. A type missing from the answer has none.
 */
@Component
public class AvailableVehicles {

    private final VehicleJpaRepository vehicles;

    AvailableVehicles(VehicleJpaRepository vehicles) {
        this.vehicles = vehicles;
    }

    /**
     * The AVAILABLE vehicles by type at {@code warehouseId}; with no warehouse (an estimate made from a carton list
     * alone, which ships from nowhere yet), those of every warehouse together.
     */
    public Map<UUID, Integer> byType(UUID warehouseId) {
        Map<UUID, Integer> out = new HashMap<>();
        (warehouseId == null ? vehicles.availableEverywhere() : vehicles.availableAt(warehouseId))
                .forEach(c -> out.merge(c.getVehicleTypeId(), Math.toIntExact(c.getVehicles()), Integer::sum));
        return out;
    }
}
