package com.stockflow.inventory.spi;

import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * Asks the module that owns return receipts how a screen names one (WF-05; kltn-docs 03 §4.2, 05 §4.4, 20 §4.4): a
 * carton's ledger records the receipt it came back on only by id, which can be neither shown nor linked. Implemented
 * by {@code procurement}; see the package documentation for why the interface lives here.
 */
public interface ReturnReceiptReferences {

    /**
     * Runs in the caller's transaction. One question for a whole page, never one per carton.
     *
     * @return each of {@code returnReceiptIds} that is a return receipt, mapped to it; anything else is absent
     */
    Map<UUID, Receipt> receiptsOf(Collection<UUID> returnReceiptIds);

    /**
     * A return receipt as a screen names and links it.
     *
     * @param shipmentId      the shipment the carrier brought back (RTO); null for a return request's receipt
     * @param shipmentCode    that shipment's code; null with it, or when the shipment is unknown
     * @param returnRequestId the return request it received; null for a shipment's receipt
     * @param confirmedAt     when the warehouse confirmed it; null while it is a draft
     */
    record Receipt(UUID id, String number, UUID orderId, UUID shipmentId, String shipmentCode, UUID returnRequestId,
                   Instant confirmedAt) {
    }
}
