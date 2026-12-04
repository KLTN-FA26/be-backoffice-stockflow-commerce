package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A shipment's outcome corrected because the carrier reported it wrongly (kltn-docs 09 §4.3 step 5, E17).
 *
 * @param outcome       what the shipment really came to: DELIVERED or DELIVERY_FAILED
 * @param failureReason required with DELIVERY_FAILED: CUSTOMER_ABSENT, REFUSED, WRONG_ADDRESS, LOST, DAMAGED, OTHER
 * @param note          required with OTHER
 * @param reason        why the carrier's report was wrong; required, kept with the correction
 * @param deliveredAt   optional, only when correcting to DELIVERED (ISO-8601): when it was delivered; absent = now.
 *                      Not in the future, not before the shipment was handed over
 * @param evidenceUploadIds required in both directions (decision 2026-12-04, 09 §4.3 step 5): 1-5 uploads from
 *                      {@code POST .../delivery-outcome-correction/uploads}, PDFs or images
 */
public record DeliveryOutcomeCorrectionRequest(
        @NotBlank @Pattern(regexp = "^(DELIVERED|DELIVERY_FAILED)$") String outcome,
        @Size(max = 24) String failureReason,
        @Size(max = 500) String note,
        @NotBlank @Size(max = 500) String reason,
        Instant deliveredAt,
        @Size(max = 5) List<UUID> evidenceUploadIds) {

    /** Without a delivery time: the moment it is corrected. */
    public DeliveryOutcomeCorrectionRequest(String outcome, String failureReason, String note, String reason) {
        this(outcome, failureReason, note, reason, null, null);
    }
}
