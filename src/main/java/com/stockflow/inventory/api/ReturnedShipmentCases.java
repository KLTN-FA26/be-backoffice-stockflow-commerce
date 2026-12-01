package com.stockflow.inventory.api;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * The delivery failure case of each shipment the carrier brought back (WF-05, kltn-docs 17 §4.15, D58), for the cartons
 * that came back on it: the warehouse sees which case its quarantined cartons belong to, and so whether Sales still
 * decide it (OPEN) or it is to be delivered again (REDELIVERY).
 *
 * <p>An interface in {@code inventory :: api} implemented <b>by the order module</b>, as {@link ReturnRequestNumbers}:
 * {@code order} already depends on {@code inventory :: api}, so inventory calling the order module would close a cycle.
 * Optional to inventory: a context without the order module answers no cases.</p>
 */
public interface ReturnedShipmentCases {

    /** By shipment id, the case of those of {@code shipmentIds} that have one ({@code uk_delivery_failure_case_shipment}). */
    Map<UUID, ShipmentCase> casesOf(Collection<UUID> shipmentIds);

    /** A case as the warehouse names it: its id and status (OPEN, REDELIVERY, REDELIVERED, CANCELLED, …). */
    record ShipmentCase(UUID caseId, String status) {
    }
}
