package com.stockflow.procurement.internal.controller.dto;

import jakarta.validation.constraints.Size;

import java.util.UUID;

/**
 * Open a return receipt (team plan 4D-2; kltn-docs 03 §4.2 step 9): exactly one of {@code shipmentId} (a shipment the
 * carrier brought back) and {@code returnRequestId} (an approved return request), and the QUARANTINE area of that
 * warehouse the goods go into. Not asked for a shipment the carrier brought back for a reason Sales decide (WF-05
 * redelivery, 2026-12-02): its cartons go back to the dispatch areas they left from, and a code sent is ignored.
 */
public record CreateReturnReceiptRequest(
        UUID shipmentId,
        UUID returnRequestId,
        @Size(max = 64) String quarantineLocationCode,
        @Size(max = 2000) String note
) {
}
