package com.stockflow.fulfillment.internal.service;

import com.stockflow.fulfillment.internal.domain.LoadFreightBudget;
import com.stockflow.fulfillment.internal.repository.FreightCostQueries;
import com.stockflow.order.api.FreightBudgets;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The budget of a load's trip as it stands (VC-11; HOP-DONG-API §1.9): the cartons on the vehicle
 * ({@link FreightCostQueries#cartonsOnVehicle}) and each line's budget per carton, fixed on the order line when its quote
 * was sent ({@link FreightBudgets}, two statements whatever the load). {@link LoadFreightBudget} does the sum.
 *
 * <p>Read in the caller's transaction and takes no lock of its own: a booking reads it under the load's lock, which
 * already holds the manifest still; a screen reads it as it is.</p>
 */
@Component
class LoadFreightBudgets {

    private final FreightCostQueries queries;
    private final FreightBudgets budgets;

    LoadFreightBudgets(FreightCostQueries queries, FreightBudgets budgets) {
        this.queries = queries;
        this.budgets = budgets;
    }

    LoadFreightBudget of(UUID loadId) {
        return ofLoads(List.of(loadId)).get(loadId);
    }

    /**
     * The budgets of several loads in the same few statements as one (review fix 2026-12-01: the review queue asked
     * per load): every load's cartons in one read, every line's budget in one batch call. A load not found has no carton:
     * its budget is NONE.
     */
    Map<UUID, LoadFreightBudget> ofLoads(Collection<UUID> loadIds) {
        if (loadIds.isEmpty()) {
            return Map.of();
        }
        List<FreightCostQueries.VehicleCarton> onVehicles = queries.cartonsOnVehicles(loadIds);
        Set<UUID> lines = new LinkedHashSet<>();
        onVehicles.stream().map(FreightCostQueries.VehicleCarton::orderLineId).filter(Objects::nonNull)
                .forEach(lines::add);
        Map<UUID, java.math.BigDecimal> perCarton = lines.isEmpty() ? Map.of() : budgets.perCartonBudgets(lines);
        Map<UUID, List<LoadFreightBudget.Carton>> byLoad = new LinkedHashMap<>();
        loadIds.forEach(id -> byLoad.put(id, new ArrayList<>()));
        onVehicles.forEach(c -> byLoad.computeIfAbsent(c.loadId(), k -> new ArrayList<>())
                .add(new LoadFreightBudget.Carton(c.orderId(), c.orderLineId())));
        Map<UUID, LoadFreightBudget> out = new LinkedHashMap<>();
        byLoad.forEach((id, cartons) -> out.put(id, LoadFreightBudget.of(cartons, perCarton)));
        return out;
    }
}
