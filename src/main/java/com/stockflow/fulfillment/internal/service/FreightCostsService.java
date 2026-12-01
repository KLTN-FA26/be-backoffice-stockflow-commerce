package com.stockflow.fulfillment.internal.service;

import com.stockflow.fulfillment.api.FreightCosts;
import com.stockflow.fulfillment.internal.domain.LoadShares;
import com.stockflow.fulfillment.internal.repository.FreightCostQueries;
import com.stockflow.fulfillment.internal.repository.FreightCostQueries.LoadCartons;
import com.stockflow.order.api.FreightCharges;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Fulfillment's answer to the freight P&L about what the vehicles cost (VC-15; HOP-DONG-API §1.12, §4.1): each load
 * dispatched in the period, its booked price, and each order's share of it ({@link LoadShares}). One statement reads
 * every load and carton of the period ({@link FreightCostQueries}); the shares are worked out here.
 *
 * <p><b>The customer filter.</b> Fulfillment does not know a shipment's customer, only its order, and the order schema
 * is not joined from here (one schema per module). When a customer is named, the orders found on the loads are asked
 * of {@code order :: api} once, in one batch call ({@link FreightCharges#of}, which answers each order's customer), and
 * the others are left out after the shares were computed over the whole load: a customer is charged for its own room
 * on a shared vehicle, not for the whole vehicle. Without a customer nothing is asked of the order module.</p>
 */
@Service
class FreightCostsService implements FreightCosts {

    private final FreightCostQueries queries;
    private final FreightCharges charges;

    FreightCostsService(FreightCostQueries queries, FreightCharges charges) {
        this.queries = queries;
        this.charges = charges;
    }

    @Override
    @Transactional(readOnly = true)
    public List<LoadShare> dispatchedBetween(Instant fromInclusive, Instant toExclusive, UUID customerIdOrNull) {
        Objects.requireNonNull(fromInclusive, "fromInclusive");
        Objects.requireNonNull(toExclusive, "toExclusive");
        if (!fromInclusive.isBefore(toExclusive)) {
            return List.of();
        }
        Map<UUID, List<LoadCartons>> byLoad = new LinkedHashMap<>();
        for (LoadCartons row : queries.dispatchedBetween(fromInclusive, toExclusive)) {
            byLoad.computeIfAbsent(row.loadId(), k -> new ArrayList<>()).add(row);
        }
        List<LoadShare> shares = new ArrayList<>();
        for (List<LoadCartons> load : byLoad.values()) {
            LoadCartons head = load.getFirst();
            List<LoadShares.Cartons> cartons = load.stream().map(r -> new LoadShares.Cartons(r.orderId(),
                    r.orderLineId(), r.cartons(), r.sized(), r.volume())).toList();
            for (LoadShares.Share share : LoadShares.of(cartons)) {
                shares.add(new LoadShare(head.loadId(), head.loadCode(), head.dispatchedAt(), head.bookedPrice(),
                        share.orderId(), share.share(), share.byCount(), share.cartonsByOrderLine()));
            }
        }
        if (customerIdOrNull == null || shares.isEmpty()) {
            return shares;
        }
        Set<UUID> orders = new LinkedHashSet<>();
        shares.forEach(s -> orders.add(s.orderId()));
        Map<UUID, FreightCharges.Charge> found = charges.of(orders);
        return shares.stream().filter(s -> {
            FreightCharges.Charge charge = found.get(s.orderId());
            return charge != null && customerIdOrNull.equals(charge.customerId());
        }).toList();
    }
}
