package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/**
 * The warehouse manager's {@code POST /shipments/{id}/delivery-outcome} (kltn-docs 09 §4.3, GT-16; contract P5): the
 * driver's {@link DeliveryRecordRequest}, entered on the driver's behalf with {@code onBehalfNote} (required) and the
 * shipment's {@code version}.
 *
 * <p>The old body's {@code outcome} (last {@code RETURNED}, the goods of a failed delivery back at the warehouse) is
 * gone since Part 7: the confirmed return receipt moves the shipment to RETURNED ({@code ShipmentReturns}).</p>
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
        @Size(max = 500) String onBehalfNote) {

    /** The delivery as the driver's body says it. */
    public DeliveryRecordRequest delivery() {
        return new DeliveryRecordRequest(result, version, podUploadIds, reservation, failureReason, failureNote,
                evidenceUploadIds, cartons, incidents, onBehalfNote);
    }
}
