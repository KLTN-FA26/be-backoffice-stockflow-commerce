package com.stockflow.fulfillment.internal.controller.dto;

import com.stockflow.fulfillment.internal.domain.DeliveryRecording;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/**
 * One shipment's delivery, recorded once (kltn-docs 09 §4.3 steps 1-5, 9; BR-28, BR-46, BR-50, BR-52, BR-53; contract
 * P5 {@code DeliveryRecordRequest}) - by the driver on the app, or by the warehouse manager on the driver's behalf
 * (GT-16) with the same body and {@code onBehalfNote}. The rules are {@link DeliveryRecording}'s.
 *
 * @param result            DELIVERED, DELIVERED_WITH_EXCEPTIONS or FAILED
 * @param version           the trip's version (the driver) or the shipment's (on behalf)
 * @param podUploadIds      1-5 proofs of delivery (uploads of kind POD), with a delivery
 * @param reservation       what the customer wrote as a reservation, with a delivery
 * @param failureReason     with FAILED: CUSTOMER_ABSENT, REFUSED, WRONG_ADDRESS, VEHICLE_ISSUE, OTHER
 * @param failureNote       required with OTHER
 * @param evidenceUploadIds 1-5 photos of the failure (kind FAILURE_EVIDENCE), with FAILED
 * @param cartons           every carton on the vehicle, with DELIVERED_WITH_EXCEPTIONS and with FAILED / REFUSED
 * @param incidents         transport incidents covering every carton MISSING or refused WET / TORN / CRUSHED not in one
 *                          already
 * @param onBehalfNote      the warehouse manager's entry only: why they enter it (required, at most 500 characters)
 */
public record DeliveryRecordRequest(
        @NotBlank String result,
        @NotNull Long version,
        @Size(max = 5) List<UUID> podUploadIds,
        @Size(max = 1000) String reservation,
        @Size(max = 24) String failureReason,
        @Size(max = 500) String failureNote,
        @Size(max = 5) List<UUID> evidenceUploadIds,
        @Size(max = 500) List<@Valid Carton> cartons,
        @Size(max = 50) List<@Valid IncidentDraft> incidents,
        @Size(max = 500) String onBehalfNote) {

    /**
     * @param outcome       RECEIVED, REFUSED or MISSING
     * @param refusalReason with REFUSED: WET, TORN, CRUSHED, WRONG_ITEM
     * @param photoUploadIds with REFUSED: 1-5 photos (kind REFUSAL)
     */
    public record Carton(@NotNull UUID packageId, @NotBlank String outcome, @Size(max = 16) String refusalReason,
                         @Size(max = 5) List<UUID> photoUploadIds, @Size(max = 500) String note) { }

    /** A transport incident recorded with the delivery (BR-53); photos of kind INCIDENT. */
    public record IncidentDraft(@NotBlank String type, @NotBlank @Size(max = 1000) String cause,
                                @NotNull @Size(min = 1) List<UUID> packageIds,
                                @Size(max = 5) List<UUID> photoUploadIds) { }

    /** The record as the rules read it. */
    public DeliveryRecording.Request toRequest() {
        return new DeliveryRecording.Request(DeliveryRecording.result(result), podUploadIds, reservation,
                DeliveryRecording.failureReason(failureReason), failureNote, evidenceUploadIds,
                cartons == null ? List.of() : cartons.stream().map(c -> new DeliveryRecording.Carton(c.packageId(),
                        DeliveryRecording.cartonOutcome(c.outcome()), DeliveryRecording.refusalReason(c.refusalReason()),
                        c.photoUploadIds(), c.note())).toList(),
                incidents == null ? List.of() : incidents.stream().map(DeliveryRecordRequest::toIncident).toList());
    }

    /** As the rules read an incident. */
    static DeliveryRecording.Incident incident(String type, String cause, List<UUID> packageIds,
                                               List<UUID> photoUploadIds) {
        return new DeliveryRecording.Incident(DeliveryRecording.incidentType(type), cause, packageIds, photoUploadIds);
    }

    private static DeliveryRecording.Incident toIncident(IncidentDraft d) {
        return incident(d.type(), d.cause(), d.packageIds(), d.photoUploadIds());
    }
}
