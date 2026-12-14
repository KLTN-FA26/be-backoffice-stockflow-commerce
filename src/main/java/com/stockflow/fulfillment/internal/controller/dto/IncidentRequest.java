package com.stockflow.fulfillment.internal.controller.dto;

import com.stockflow.fulfillment.internal.domain.DeliveryRecording;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/**
 * A transport incident recorded on its own (kltn-docs 09 §4.3 step 9, BR-53; contract P5 {@code IncidentRequest}): by
 * the driver on the road, or by the warehouse manager on the load's page.
 *
 * @param type           LOST, DAMAGED or OTHER
 * @param packageIds     the cartons (at least one), of the trip - of {@code shipmentId} when it names one
 * @param photoUploadIds up to 5 photos (uploads of kind INCIDENT)
 * @param version        the trip's version
 */
public record IncidentRequest(@NotBlank String type, @NotBlank @Size(max = 1000) String cause,
                              @NotNull @Size(min = 1, max = 500) List<UUID> packageIds, UUID shipmentId,
                              @Size(max = 5) List<UUID> photoUploadIds, @NotNull Long version) {

    /** The incident as the rules read it. */
    public DeliveryRecording.Incident toIncident() {
        return DeliveryRecordRequest.incident(type, cause, packageIds, photoUploadIds);
    }
}
