package com.stockflow.fulfillment.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One shipment with its parcels and timeline (who recorded each step, 09 BR-02). Staff only.
 *
 * <p>{@code undoneDeliveredAt} (audit r3 EINV-1): the screen that corrects the shipment back to delivered fills its time
 * with it, and warns when the day entered differs - the old invoice then stays reduced and a new one is drawn up. It
 * reached the service's detail but not this answer, so the back office never received it.</p>
 */
public record ShipmentResponse(ShipmentRowResponse shipment, String partialNote, String failureNote,
                               Instant cancelledAt, List<Parcel> packages, List<Step> timeline,
                               List<ReasonCorrection> reasonCorrections,
                               @Schema(description = "Audit r3 EINV-1: while the shipment is DELIVERY_FAILED by the "
                                       + "warehouse manager's correction of a delivery, the time of the delivery that "
                                       + "correction undid - what a correction back to DELIVERED is dated by when it "
                                       + "sends no deliveredAt. Null otherwise.", nullable = true)
                               Instant undoneDeliveredAt,
                               @Schema(description = "P5: what the driver recorded (or the warehouse manager on their "
                                       + "behalf) at the delivery point; null before the shipment's delivery is "
                                       + "recorded.", nullable = true)
                               DeliveryRecord deliveryRecord,
                               @Schema(description = "P6: the warehouse manager's corrections of the delivery result, "
                                       + "newest first, each with its files (proofs of delivery through "
                                       + ".../pod-files/{fileId}, a failure's through "
                                       + ".../delivery-outcome-corrections/{id}/files/{fileId}).")
                               List<Correction> corrections) {

    /**
     * A correction of the delivery result (contract P6 {@code ShipmentResponse.corrections[]}).
     *
     * @param receivedBefore the cartons received before it; {@code receivedAfter} after it
     */
    public record Correction(UUID correctionId, String fromStatus, String toStatus, int receivedBefore,
                             int receivedAfter, boolean cartonOutcomesChanged, String reason, String failureReason,
                             Instant correctedAt, String correctedByName, List<File> files) { }

    /**
     * The result in force after the corrections (contract P6 {@code deliveryRecord.current}): the shipment's status and
     * its cartons.
     */
    public record Current(String status, List<Carton> cartons, int receivedCartons, int refusedCartons,
                          int missingCartons) { }

    /**
     * The shipment's delivery record as the driver - or the warehouse manager on their behalf - recorded it, never
     * changed (09 §4.3, BR-50; contract P5), with {@code current}, the result in force after the corrections (P6); files
     * through
     * {@code GET /shipments/{id}/files/{fileId}/download-url}.
     */
    public record DeliveryRecord(String result, Instant recordedAt, String recordedByName, boolean enteredOnBehalf,
                                 String onBehalfNote, java.time.LocalDate deliveredOn, String failureReason,
                                 String failureNote, String reservation, List<File> podFiles, List<File> evidenceFiles,
                                 List<Carton> cartons, int receivedCartons, int refusedCartons, int missingCartons,
                                 Current current) { }

    /** One carton of the record. */
    public record Carton(UUID packageId, String labelCode, String lpn, String sku, String productName, String outcome,
                         String refusalReason, String note, List<File> photos) { }

    /** A file of the record. */
    public record File(UUID fileId, String fileName, String contentType) { }

    public record Parcel(UUID packageId, String labelCode, String status, BigDecimal weightKg, BigDecimal lengthCm,
                         BigDecimal widthCm, BigDecimal heightCm) {
    }

    /** A failure reason the warehouse manager corrected (09 edge "hoàn hàng khi còn Handed Over"). */
    public record ReasonCorrection(String fromReason, String fromNote, String toReason, String toNote, String reason,
                                   UUID correctedBy, String correctedByName, Instant correctedAt) {
    }

    /**
     * @param source MANUAL (a person recorded it); steps the carrier's webhook wrote before 2026-12-02 keep
     *               CARRIER_WEBHOOK
     */
    public record Step(String status, Instant occurredAt, UUID recordedBy, String recordedByName, String note,
                       String source) {
    }
}
