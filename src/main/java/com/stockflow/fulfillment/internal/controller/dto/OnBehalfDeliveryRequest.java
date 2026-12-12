package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/**
 * The warehouse manager's {@code POST /shipments/{id}/delivery-outcome} (kltn-docs 09 §4.3, GT-16; contract P5): the
 * driver's {@link DeliveryRecordRequest}, entered on the driver's behalf with {@code onBehalfNote} (required) and the
 * shipment's {@code version}.
 *
 * <p>{@code outcome} is what remains of the body of before: only {@code RETURNED} - the goods of a failed delivery
 * back at the warehouse - which no delivery record is, and which the return receipt takes over in P7. Every other
 * field of the old body ({@code failureReason}/{@code note}/{@code deliveredAt}/{@code evidenceUploadIds} with
 * DELIVERED or DELIVERY_FAILED) is gone.</p>
 */
public record OnBehalfDeliveryRequest(
        @Size(max = 32) String result,
        Long version,
        @Size(max = 5) List<UUID> podUploadIds,
        @Size(max = 1000) String reservation,
        @Size(max = 24) String failureReason,
        @Size(max = 500) String failureNote,
        @Size(max = 5) List<UUID> evidenceUploadIds,
        @Size(max = 500) List<DeliveryRecordRequest.@Valid Carton> cartons,
        @Size(max = 50) List<DeliveryRecordRequest.@Valid IncidentDraft> incidents,
        @Size(max = 500) String onBehalfNote,
        @Pattern(regexp = "^RETURNED$") String outcome) {

    /** Only the goods-back step of before: no delivery record. */
    public boolean returned() {
        return "RETURNED".equals(outcome) && (result == null || result.isBlank());
    }

    /** The delivery as the driver's body says it. */
    public DeliveryRecordRequest delivery() {
        return new DeliveryRecordRequest(result, version, podUploadIds, reservation, failureReason, failureNote,
                evidenceUploadIds, cartons, incidents, onBehalfNote);
    }
}
