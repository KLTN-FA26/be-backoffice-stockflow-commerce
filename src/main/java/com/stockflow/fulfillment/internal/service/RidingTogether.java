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
    private final com.stockflow.fulfillment.internal.repository.PackJpaRepository packs;

    RidingTogether(OrderService orders, ShipmentJpaRepository shipments, PickJpaRepository picks,
                   com.stockflow.fulfillment.internal.repository.PackJpaRepository packs) {
        this.orders = orders;
        this.shipments = shipments;
        this.picks = picks;
        this.packs = packs;
    }

    /**
     * The orders' shipments waiting for dispatch, split into riders and the batch's own.
     *
     * @param riderCases each rider shipment's delivery failure case
     */
    record Flight(UUID orderId, Set<UUID> riders, Set<UUID> partners, Map<UUID, UUID> riderCases) {

        /** What {@code shipmentId} must leave with: a rider's partners, a partner's riders. */
        List<UUID> partnersOf(UUID shipmentId) {
            if (riders.contains(shipmentId)) {
                return List.copyOf(partners);
            }
            return partners.contains(shipmentId) ? List.copyOf(riders) : List.of();
        }
    }

    /**
     * One {@link Flight} per order among {@code orderIds} whose returned goods ride with its batch; read only, in a
     * fixed number of statements (round 3 m-5): the orders' flights, their shipments, packs and picks once each.
     */
    Map<UUID, Flight> flightsOf(Collection<UUID> orderIds) {
        Map<UUID, Flight> flights = new HashMap<>();
        if (orderIds == null || orderIds.isEmpty()) {
            return flights;
        }
        Set<UUID> together = orders.leavingOnOneVehicle(Set.copyOf(orderIds));
        if (together.isEmpty()) {
            return flights;
        }
        List<ShipmentJpaEntity> waiting = shipments.findByOrderIdIn(together).stream()
                .filter(row -> row.getStatus() == ShipmentStatus.READY_TO_DISPATCH).toList();
        Map<UUID, UUID> pickOfPack = new HashMap<>();
        Set<UUID> packIds = waiting.stream().map(ShipmentJpaEntity::getPackId).filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
        if (!packIds.isEmpty()) {
            packs.findAllById(packIds).forEach(pack -> pickOfPack.put(pack.getId(), pack.getPickId()));
        }
        Map<UUID, UUID> caseOfPick = new HashMap<>();
        if (!pickOfPack.isEmpty()) {
            picks.findAllById(Set.copyOf(pickOfPack.values())).stream().filter(pick -> pick.getRedeliveryCaseId() != null)
                    .forEach(pick -> caseOfPick.put(pick.getId(), pick.getRedeliveryCaseId()));
        }
        for (UUID orderId : together) {
            Set<UUID> riders = new java.util.HashSet<>();
            Set<UUID> partners = new java.util.HashSet<>();
            Map<UUID, UUID> riderCases = new HashMap<>();
            for (ShipmentJpaEntity row : waiting) {
                if (!row.getOrderId().equals(orderId)) {
                    continue;
                }
                UUID caseId = row.getPackId() == null ? null : caseOfPick.get(pickOfPack.get(row.getPackId()));
                if (caseId != null) {
                    riders.add(row.getId());
                    riderCases.put(row.getId(), caseId);
                } else {
                    partners.add(row.getId());
                }
            }
            flights.put(orderId, new Flight(orderId, riders, partners, riderCases));
        }
        return flights;
    }

    /**
     * Round 2 N2, round 3 m-2 / R3-4: returned goods riding with the next batch leave in that batch's load plan, on a
     * vehicle carrying a shipment of it - never on a trip of their own, whatever the order's partial-shipment setting.
     * The batch itself may use as many vehicles as it needs. Checked when a plan is confirmed and when a vehicle
     * leaves.
     *
     * @param vehiclesOfShipment the vehicles of one plan each shipment's parcels are placed on
     * @throws com.stockflow.common.error.BusinessException {@code DELIVERY_FAILURE_REDELIVERY_NOT_TOGETHER}
     */
    void requireRidersWithTheirBatch(Map<UUID, Set<UUID>> vehiclesOfShipment) {
        if (vehiclesOfShipment.isEmpty()) {
            return;
        }
        Map<UUID, ShipmentJpaEntity> rows = shipments.findByIdIn(vehiclesOfShipment.keySet()).stream()
                .collect(Collectors.toMap(ShipmentJpaEntity::getId, java.util.function.Function.identity()));
        for (Flight flight : flightsOf(rows.values().stream().map(ShipmentJpaEntity::getOrderId)
                .collect(Collectors.toSet())).values()) {
            Set<UUID> batchVehicles = new java.util.HashSet<>();
            flight.partners().forEach(id -> batchVehicles.addAll(vehiclesOfShipment.getOrDefault(id, Set.of())));
            for (UUID rider : flight.riders()) {
                Set<UUID> carrying = vehiclesOfShipment.get(rider);
                if (carrying == null) {
                    continue;
                }
                String code = rows.containsKey(rider) ? rows.get(rider).getCode() : rider.toString();
                if (batchVehicles.isEmpty() || !batchVehicles.containsAll(carrying)) {
                    throw new com.stockflow.common.error.BusinessException(
                            com.stockflow.common.error.ErrorCode.DELIVERY_FAILURE_REDELIVERY_NOT_TOGETHER,
                            ("Shipment %s carries returned goods that ride with the next batch; place it on a vehicle "
                                    + "of this plan that carries that batch").formatted(code),
                            List.of(com.stockflow.common.api.FieldError.of("shipmentCode", code)));
                }
            }
        }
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
