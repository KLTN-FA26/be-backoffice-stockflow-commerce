package com.stockflow.fulfillment.internal.service;

import com.stockflow.fulfillment.internal.domain.LoadFreightBudget;
import com.stockflow.fulfillment.internal.repository.FreightCostQueries;
import com.stockflow.order.api.FreightBudgets;
import org.springframework.stereotype.Component;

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
        List<FreightCostQueries.VehicleCarton> onVehicle = queries.cartonsOnVehicle(loadId);
        Set<UUID> lines = new LinkedHashSet<>();
        onVehicle.stream().map(FreightCostQueries.VehicleCarton::orderLineId).filter(Objects::nonNull)
                .forEach(lines::add);
        Map<UUID, java.math.BigDecimal> perCarton = lines.isEmpty() ? Map.of() : budgets.perCartonBudgets(lines);
        return LoadFreightBudget.of(onVehicle.stream()
                .map(c -> new LoadFreightBudget.Carton(c.orderId(), c.orderLineId())).toList(), perCarton);
    }
}
