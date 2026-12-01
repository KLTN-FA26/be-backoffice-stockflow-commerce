package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.inventory.api.HoldView;
import com.stockflow.inventory.api.InventoryService;
import com.stockflow.order.internal.domain.DeliveryFailureCase;
import com.stockflow.order.internal.domain.DeliveryFailureCases;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/**
 * WF-05 redelivery round 5 m5-1: one case whose ride left without it has its decision withdrawn
 * ({@code DeliveryFailureCase.missedTheRide}) - a bean of its own so the audit trail records an entry per case actually
 * withdrawn. On {@code OrderServiceImpl.withdrawMissedRides} the annotation recorded SUCCESS on every call, the many
 * that find nothing missed included, so the trail claimed withdrawals that never happened.
 *
 * <p>Package-private class, public method: proxied by CGLIB, as {@code AuditWriter}. Runs in the caller's transaction,
 * under the order's lock the caller took.</p>
 */
@Component
class MissedRideWithdrawal {

    private final DeliveryFailureCases cases;
    private final InventoryService inventory;

    MissedRideWithdrawal(DeliveryFailureCases cases, InventoryService inventory) {
        this.cases = cases;
        this.inventory = inventory;
    }

    /**
     * Releases the case's holds on stock not picked - a SKU reservation ALLOCATED lives on in its allocations, released
     * here - and withdraws its decision as MISSED_RIDE.
     */
    @Auditable(action = AuditAction.TRANSITION, resourceType = "delivery-failure-case", resourceId = "#failure.id()",
            details = "{withdrawn: 'MISSED_RIDE'}")
    public void withdraw(DeliveryFailureCase failure, Instant at) {
        Set<UUID> ids = new LinkedHashSet<>();
        cases.holdsOf(failure.id()).forEach(hold -> ids.add(hold.reservationId()));
        if (!ids.isEmpty()) {
            inventory.holds(ids).stream()
                    .filter(hold -> hold.status() == HoldView.Status.HELD)
                    .forEach(hold -> inventory.release(hold.reservationId(), "MANUAL_OVERRIDE"));
        }
        failure.missedTheRide(at);
        cases.save(failure);
    }
}
