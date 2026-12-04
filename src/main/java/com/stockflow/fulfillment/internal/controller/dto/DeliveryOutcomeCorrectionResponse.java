package com.stockflow.fulfillment.internal.controller.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A correction of a shipment's outcome by hand (kltn-docs 09 §4.3 step 5, E17) with the files that prove it (decision
 * 2026-12-04). Staff only.
 *
 * @param files the correction's evidence, oldest first; {@code proofOfDelivery} true for a correction to DELIVERED,
 *              whose files are the shipment's proofs of delivery (downloaded through .../pod-files/{fileId}), false
 *              for a correction to DELIVERY_FAILED (downloaded through .../delivery-outcome-corrections/{id}/files)
 */
public record DeliveryOutcomeCorrectionResponse(UUID correctionId, String fromStatus, String toStatus,
                                                String failureReason, String failureNote, String reason,
                                                UUID correctedBy, String correctedByName, Instant correctedAt,
                                                List<EvidenceFile> files) {

    public record EvidenceFile(UUID fileId, String fileName, String contentType, long sizeBytes, UUID uploadedBy,
                               String uploadedByName, Instant uploadedAt, boolean proofOfDelivery) {
    }
}
