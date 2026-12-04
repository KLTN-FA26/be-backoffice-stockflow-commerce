package com.stockflow.fulfillment.internal.service;

import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.repository.PackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.order.api.OrderService;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Collection;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * WF-05 redelivery round 3 R3-4, round 4 R4-1 (owner), round 5 R5-1: a load plan has finished - DISPATCHED, whatever
 * took it there: its last vehicle left, or was dropped, called off when emptied by cancelled orders, or cancelled under
 * control. Returned goods that were to ride with a batch of it and are on none of its vehicles that left missed their
 * ride: the order withdraws their decision for Sales to decide again ({@code OrderService.withdrawMissedRides}, which
 * also checks the batch was handed over in full). Before round 5 only a departure asked, so a plan finished by a drop
 * or a call-off left the rider released for ever - its stock held, every later release refused.
 *
 * <p>Called from {@code PlanVehicles.completeIfDispatched}, the one place a plan turns DISPATCHED, under the plan's
 * lock and in its transaction; the order's lock is taken after it, as at every departure.</p>
 */
@Component
class MissedRides {

    private final RidingTogether ridingTogether;
    private final PackageJpaRepository packages;
    private final ShipmentJpaRepository shipments;
    private final OrderService orders;

    MissedRides(RidingTogether ridingTogether, PackageJpaRepository packages, ShipmentJpaRepository shipments,
                OrderService orders) {
        this.ridingTogether = ridingTogether;
        this.packages = packages;
        this.shipments = shipments;
        this.orders = orders;
    }

    /**
     * @param carried the parcels placed on the plan's vehicles that left; their orders are the ones asked
     * @param by      who finished the plan; null when the system did (an order's cancellation)
     */
    void afterPlanFinished(Collection<UUID> carried, UUID by, Instant at) {
        if (carried.isEmpty()) {
            return;
        }
        Set<UUID> carriedShipments = packages.findAllById(carried).stream().map(PackageJpaEntity::getShipmentId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        if (carriedShipments.isEmpty()) {
            return;
        }
        Set<UUID> orderIds = shipments.findByIdIn(carriedShipments).stream().map(ShipmentJpaEntity::getOrderId)
                .collect(Collectors.toSet());
        for (RidingTogether.Flight flight : ridingTogether.flightsOf(orderIds).values()) {
            if (!flight.partners().isEmpty()) {
                // Part of the batch still waits for a vehicle (another plan): the ride has not gone yet.
                continue;
            }
            Set<UUID> stillRiding = flight.riders().stream().filter(carriedShipments::contains)
                    .map(rider -> flight.riderCases().get(rider)).collect(Collectors.toSet());
            orders.withdrawMissedRides(flight.orderId(), stillRiding, by, at);
        }
    }
}
