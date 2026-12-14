package com.stockflow.fulfillment.internal.controller.dto;

import com.stockflow.fulfillment.internal.domain.DeliveryRecording;
import com.stockflow.fulfillment.internal.service.OutcomeCorrections;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/**
 * The warehouse manager's correction of a delivery result (kltn-docs 09 §4.3 step 10, §5.1; E17; contract P6
 * {@code OutcomeCorrectionRequest}, replacing the body of before {@code {toStatus, failureReason, note, reason,
 * evidenceUploadIds}}). The new result is shaped as a driver's record of it ({@link DeliveryRecordRequest}).
 *
 * @param outcome           DELIVERED, DELIVERED_WITH_EXCEPTIONS or DELIVERY_FAILED
 * @param version           the shipment's version
 * @param reason            why the result in force was wrong; required, at most 500 characters
 * @param evidenceUploadIds 1-5 files (uploads through {@code POST /shipments/{id}/delivery-outcome/uploads}: kind POD
 *                          when the new result has cartons received, FAILURE_EVIDENCE when it failed)
 * @param reservation       what the customer wrote as a reservation, with a delivery
 * @param failureReason     with DELIVERY_FAILED: CUSTOMER_ABSENT, REFUSED, WRONG_ADDRESS, VEHICLE_ISSUE, OTHER
 * @param failureNote       required with OTHER
 * @param cartons           every carton on the vehicle, with DELIVERED_WITH_EXCEPTIONS and with DELIVERY_FAILED /
 *                          REFUSED; a carton refused before for the same criterion keeps its photos
 * @param incidents         transport incidents covering every carton MISSING or refused WET / TORN / CRUSHED not in a
 *                          standing one (BR-53)
 */
public record OutcomeCorrectionRequest(
        @NotBlank String outcome,
        @NotNull Long version,
        @NotBlank @Size(max = 500) String reason,
        @Size(max = 20) List<UUID> evidenceUploadIds,
        @Size(max = 1000) String reservation,
        @Size(max = 24) String failureReason,
        @Size(max = 500) String failureNote,
        @Size(max = 500) List<DeliveryRecordRequest.@Valid Carton> cartons,
        @Size(max = 50) List<DeliveryRecordRequest.@Valid IncidentDraft> incidents) {

    /** The correction as the service takes it. */
    public OutcomeCorrections.Correction toCorrection() {
        return new OutcomeCorrections.Correction(outcome, version, reason, evidenceUploadIds, reservation,
                failureReason, failureNote,
                cartons == null ? List.of() : cartons.stream().map(c -> new DeliveryRecording.Carton(c.packageId(),
                        DeliveryRecording.cartonOutcome(c.outcome()), DeliveryRecording.refusalReason(c.refusalReason()),
                        c.photoUploadIds(), c.note())).toList(),
                incidents == null ? List.of() : incidents.stream().map(i -> new DeliveryRecording.Incident(
                        DeliveryRecording.incidentType(i.type()), i.cause(), i.packageIds(), i.photoUploadIds()))
                        .toList());
    }
}
