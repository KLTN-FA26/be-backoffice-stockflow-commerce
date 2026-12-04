package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * What the carrier reported for a shipment (kltn-docs 09 §4.3).
 *
 * @param outcome       DELIVERED, DELIVERY_FAILED or RETURNED
 * @param failureReason required with DELIVERY_FAILED: CUSTOMER_ABSENT, REFUSED, WRONG_ADDRESS, LOST, DAMAGED, OTHER
 * @param note          required with OTHER; staff only, never shown to the customer
 * @param deliveredAt   optional, only with DELIVERED (ISO-8601): when the carrier delivered it, which dates the order's
 *                      delivery and the shipment's draft invoice (09 §4.3 step 2); absent = now. Not in the future,
 *                      not before the shipment was handed over
 * @param evidenceUploadIds required with DELIVERED, none with another outcome (decision 2026-12-04, 09 §4.3 step 2):
 *                      1-5 uploads from {@code POST .../delivery-outcome/uploads}, PDFs or images, kept as the
 *                      shipment's proofs of delivery in the same transaction as the outcome
 */
public record DeliveryOutcomeRequest(@NotBlank @Pattern(regexp = "^(DELIVERED|DELIVERY_FAILED|RETURNED)$") String outcome,
                                     @Size(max = 24) String failureReason,
                                     @Size(max = 500) String note,
                                     Instant deliveredAt,
                                     @Size(max = 5) List<UUID> evidenceUploadIds) {

    /** Without a delivery time: the moment it is recorded. */
    public DeliveryOutcomeRequest(String outcome, String failureReason, String note) {
        this(outcome, failureReason, note, null, null);
    }
}
