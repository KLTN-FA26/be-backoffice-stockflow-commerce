package com.stockflow.fulfillment.internal.service;

import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.repository.PickJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.order.api.OrderService;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * WF-05 redelivery review M4 / round 2 N2 (owner decision 4; 17 §4.15 step 64 "phải lên cùng một xe", read as "no extra
 * trip for the returned goods"): of an order whose returned goods ride with its batch in flight
 * ({@link OrderService#leavingOnOneVehicle}), which shipments waiting for dispatch must leave together - each rider (a
 * shipment of a redelivery's pick) with the batch's own shipments, and the reverse. The load planner and dispatch show
 * it ({@code ridesWithShipmentIds}); dispatch enforces it ({@code DispatchService.requireRidersWithTheirBatch}). The
 * batch's own shipments may spread over several vehicles; only a rider is tied to them.
 */
@Component
class RidingTogether {

    private final OrderService orders;
    private final ShipmentJpaRepository shipments;
    private final PickJpaRepository picks;

    RidingTogether(OrderService orders, ShipmentJpaRepository shipments, PickJpaRepository picks) {
        this.orders = orders;
        this.shipments = shipments;
        this.picks = picks;
    }

    /** The orders' shipments waiting for dispatch, split into riders and the batch's own. */
    record Flight(UUID orderId, Set<UUID> riders, Set<UUID> partners) {

        /** What {@code shipmentId} must leave with: a rider's partners, a partner's riders. */
        List<UUID> partnersOf(UUID shipmentId) {
            if (riders.contains(shipmentId)) {
                return List.copyOf(partners);
            }
            return partners.contains(shipmentId) ? List.copyOf(riders) : List.of();
        }
    }

    /** One {@link Flight} per order among {@code orderIds} whose returned goods ride with its batch; read only. */
    Map<UUID, Flight> flightsOf(Collection<UUID> orderIds) {
        Map<UUID, Flight> flights = new HashMap<>();
        if (orderIds == null || orderIds.isEmpty()) {
            return flights;
        }
        for (UUID orderId : orders.leavingOnOneVehicle(Set.copyOf(orderIds))) {
            List<ShipmentJpaEntity> waiting = shipments.findByOrderIdOrderByReadyAtAscIdAsc(orderId).stream()
                    .filter(row -> row.getStatus() == ShipmentStatus.READY_TO_DISPATCH).toList();
            Set<UUID> riders = waiting.stream()
                    .filter(row -> row.getPackId() != null && picks.redeliveryCaseOfPack(row.getPackId()).isPresent())
                    .map(ShipmentJpaEntity::getId).collect(Collectors.toSet());
            Set<UUID> partners = waiting.stream().map(ShipmentJpaEntity::getId).filter(id -> !riders.contains(id))
                    .collect(Collectors.toSet());
            flights.put(orderId, new Flight(orderId, riders, partners));
        }
        return flights;
    }

    /** Per shipment of {@code rows}, the shipments it must leave with; absent when none. */
    Map<UUID, List<UUID>> partnersOf(Collection<ShipmentJpaEntity> rows) {
        Map<UUID, Flight> flights = flightsOf(rows.stream().map(ShipmentJpaEntity::getOrderId)
                .collect(Collectors.toSet()));
        Map<UUID, List<UUID>> out = new HashMap<>();
        for (ShipmentJpaEntity row : rows) {
            Flight flight = flights.get(row.getOrderId());
            List<UUID> with = flight == null ? List.of() : new ArrayList<>(flight.partnersOf(row.getId()));
            if (!with.isEmpty()) {
                with.sort(null);
                out.put(row.getId(), with);
            }
        }
        return out;
    }
}
