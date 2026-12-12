package com.stockflow.fulfillment.internal.controller.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A load with its manifest: the shipments on it, their parcels and which are on the vehicle (kltn-docs 09 §4.2).
 *
 * @param warehouseName        the load's warehouse (the dispatch warehouse the booking slip names); null only if the
 *                             warehouse can no longer be read
 * @param expectedPackageCount the sealed parcels of the shipments on the manifest
 * @param loadedPackageCount   of those, scanned onto the vehicle
 * @param version              send it back with the handover or the removal of a shipment
 * @param loadPlanId           the plan this load is a vehicle of (SCRUM-392), with its code, the vehicle's seq and type
 *                             code; the parcels listed are those the plan placed on it. Absent only on a load of the
 *                             parcel shipping that was removed
 * @param bookedAt             history: when the vehicle of before was booked; null on a trip assigned
 * @param pendingUnloads       parcels of cancelled orders still on the vehicle: unload them (POST .../unloads) before
 *                             the handover (409 LOAD_UNLOAD_PENDING)
 * @param cancelReasonCode     XE_HONG, SAI_XE, KIEN_KHONG_VUA or KHAC when it was called off under control (SCRUM-474);
 *                             {@code cancelReason} is then the note; absent for any other cancellation
 * @param replacementLoadId    on a vehicle called off under control: the live load (PLANNED, same plan vehicle and
 *                             layout) that took its place, with {@code replacementLoadCode}; absent when nothing replaced
 *                             it (it had nothing left to carry) and on every other load
 * @param carrierBookingToCancel CANCELLED after it was booked (the plan reopened or cancelled, or the system called it
 *                             off with nothing left to carry - {@code cancelReason} "auto-cancelled: ..."): the
 *                             vehicle booked outside the system is still booked there - cancel it there
 * @param code                 the trip code (09 BR-24): {@code <company>-<warehouse code>-<YYMMDD>-<sequence>-<check
 *                             digit>}, made when the plan was confirmed; {@code LD-...} on a trip of before
 * @param vehiclePlate         the plate, and {@code driverName} / {@code driverPhone} the driver, copied onto the trip
 *                             when it was assigned (XR-2, q2): what every paper and notification prints; on a trip of
 *                             before, what its booking recorded
 * @param waybillNo            history: the waybill number of a vehicle booked before XR-2; read-only, null on a trip
 *                             assigned. {@code bookedAt}, {@code bookedBy*}, {@code bookedPrice*}, {@code bookingNote}
 *                             and {@code bookingCancel*} are that booking's, read-only likewise
 * @param bookingNote          history: the note typed with the booking of before; null when none
 * @param assignedVehicle      the company's vehicle on the trip (XR-2); null while not assigned and on trips of before
 * @param assignedDriver       the driver on the trip, name and phone as copied; null likewise
 * @param assignedAt           when the vehicle and driver were assigned, by {@code assignedBy} / {@code assignedByName};
 *                             {@code assignmentNote} the optional note
 * @param vehicle              the vehicle the plan put this load on (NC-1b): type name and cargo box, read-only here -
 *                             changed by "Đổi loại xe" in the plan; null on a load with no plan vehicle
 * @param loadingStartedByName the display name of {@code loadingStartedBy}; null before loading started or if unknown
 * @param bookedByName         the display name of {@code bookedBy}; null while not booked or if unknown
 * @param warehouseCode        the code (prefix) of {@code warehouseId}; null only if the warehouse can no longer be read
 * @param bookedPrice          VC-11: the price agreed for the booking, whole VND excluding VAT, with
 *                             {@code bookedPriceAt}, when it was recorded; null while not booked, or booked before the
 *                             price was recorded
 * @param trackingMilestones   09 §4.5, BR-51: the trip's journey in the order recorded - DEPARTED, ARRIVED (per
 *                             shipment), RETURNED, tapped by the driver or entered on the driver's behalf (GT-16) -
 *                             and the PICKED_UP / IN_TRANSIT typed before; empty when none
 * @param orders               the orders of {@code shipments}, each once, by order number - the same list the load's row
 *                             in {@code GET /loads} carries
 * @param documentPack         the latest print of the vehicle's handover document pack; null while none was printed, and
 *                             on a load that is planned or cancelled
 * @param missingForPack       what an assigned vehicle still lacks before its pack can be printed:
 *                             {@code DRIVER_NOT_ELIGIBLE} (the assigned driver's profile was stopped, moved, the account
 *                             closed or taken off the warehouse since: the handover would refuse it, assign another),
 *                             {@code REPRINT} (a carton whose label is to be printed again); a LOADING trip of before
 *                             also {@code DRIVER}, {@code PLATE}, {@code WAYBILL}; empty when nothing, and on a trip not
 *                             assigned. Only the load's detail carries it
 * @param completedAt          "Về kho" (BR-55): when the trip came back to its warehouse (COMPLETED), by
 *                             {@code completedByName}; {@code completedOnBehalf} when the warehouse manager entered it for
 *                             the driver (GT-16). Null / false until then
 */
public record LoadResponse(UUID loadId, String code, UUID warehouseId, String warehouseName, String status,
                           String vehiclePlate, String driverName,
                           String driverPhone, Instant loadingStartedAt, UUID loadingStartedBy, Instant dispatchedAt,
                           UUID dispatchedBy, String dispatchedByName, String carrierRepresentative,
                           String signatureRef, String handoverNote, Instant cancelledAt, String cancelReason,
                           int shipmentCount, int expectedPackageCount, int loadedPackageCount, long version,
                           List<Shipment> shipments, UUID loadPlanId,
                           String loadPlanCode, Integer vehicleSeq, String vehicleTypeCode, Instant bookedAt,
                           UUID bookedBy, Instant bookingCancelledAt, String bookingCancelReason,
                           List<PendingUnload> pendingUnloads, boolean carrierBookingToCancel,
                           String cancelReasonCode,
                           @JsonInclude(JsonInclude.Include.NON_NULL) UUID replacementLoadId,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String replacementLoadCode,
                           String waybillNo,
                           @JsonInclude(JsonInclude.Include.NON_EMPTY) List<HandoverWarning> handoverWarnings,
                           String loadingStartedByName, String bookedByName, String warehouseCode,
                           BigDecimal bookedPrice, Instant bookedPriceAt, List<TrackingMilestone> trackingMilestones,
                           List<LoadOrderResponse> orders, DocumentPack documentPack, List<String> missingForPack,
                           String bookingNote, Vehicle vehicle, AssignedVehicleResponse assignedVehicle,
                           AssignedDriverResponse assignedDriver, Instant assignedAt, UUID assignedBy,
                           String assignedByName, String assignmentNote, Instant completedAt,
                           String completedByName, boolean completedOnBehalf, List<Incident> incidents) {

    /** A transport incident of the trip (09 BR-53; P5), oldest first; {@code shipmentCode} null when none named. */
    public record Incident(UUID incidentId, String type, String cause, UUID shipmentId, String shipmentCode,
                           List<IncidentPackage> packages, List<File> photos, Instant recordedAt,
                           String recordedByName, boolean enteredByManager, Instant cancelledAt,
                           String cancelReason) { }

    /** A carton of an incident. */
    public record IncidentPackage(UUID packageId, String labelCode, String lpn) { }

    /** A photo, downloaded through {@code GET /loads/{id}/files/{fileId}/download-url}. */
    public record File(UUID fileId, String fileName, String contentType) { }

    /**
     * The vehicle of the load plan (decision NC-1b): its type and the cargo box the plan was calculated for.
     *
     * @param boxLengthMm inside length of the cargo box, mm; {@code boxWidthMm} and {@code boxHeightMm} likewise
     * @param maxPayloadKg the payload, kg
     */
    public record Vehicle(UUID typeId, String typeCode, String typeName, String kind, int boxLengthMm, int boxWidthMm,
                          int boxHeightMm, BigDecimal maxPayloadKg) {
    }

    /**
     * The latest print of the vehicle's handover document pack (09 BR-37): who printed it and when, whether the load still
     * says what the paper says, and the documents to tick at the handover.
     *
     * @param current false once a shipment, a carton, a delivery address, the vehicle or the driver (a new
     *                assignment) changed after the print: the handover is refused (409 LOAD_DOCUMENTS_OUTDATED) until it is printed
     *                again
     */
    public record DocumentPack(UUID printId, Instant printedAt, UUID printedBy, String printedByName, boolean current,
                               List<PackDocument> documents) {
    }

    /**
     * One document of the pack: {@code key} is what the handover sends back ({@code ISSUE_VOUCHER:<orderId>},
     * {@code MANIFEST}, {@code DELIVERY_NOTE:<shipmentId>}, {@code LOADING_SHEET}), {@code kind} the first part of it,
     * {@code refCode} the code the screen names it by (the voucher's number, the shipment's code, ...).
     */
    public record PackDocument(String key, String kind, String refCode) {
    }

    /**
     * 4B-8 (kltn-docs 08 BR-11, 09 BR-18): an order on the vehicle whose goods may not leave yet, answered when loading
     * starts - the handover refuses the vehicle until it may. {@code reasonCodes} lists every reason (money owed and a
     * window not yet open together), {@code reasonCode} is the first, kept for callers that read one.
     */
    public record HandoverWarning(UUID orderId, String orderNumber, String reasonCode, List<String> reasonCodes,
                                  java.math.BigDecimal amountDue, String currency,
                                  @JsonInclude(JsonInclude.Include.NON_NULL) Integer deliveryBatchSeq,
                                  @JsonInclude(JsonInclude.Include.NON_NULL) java.time.LocalDate windowStart) {
    }

    /**
     * A milestone of the journey (09 §4.5, BR-51): DEPARTED, ARRIVED (of {@code shipmentId} / {@code shipmentCode}) or
     * RETURNED at {@code recordedAt}, the moment it was tapped, by {@code recordedBy} / {@code recordedByName} - the
     * driver, or the warehouse manager on the driver's behalf ({@code enteredOnBehalf}, with {@code note}, GT-16). On a
     * milestone of before (PICKED_UP, IN_TRANSIT; read-only) {@code carrierReportedAt} is when the carrier said it
     * happened and {@code recordedAt} when it was typed ({@code recordedBy} null on the rows the carrier's webhook wrote
     * before 2026-12-02); {@code reportedAt} is the same as {@code carrierReportedAt}, kept for the screens that read
     * it.
     */
    public record TrackingMilestone(String milestone, Instant reportedAt, Instant carrierReportedAt,
                                    Instant recordedAt, UUID recordedBy, String recordedByName, UUID shipmentId,
                                    String shipmentCode, boolean enteredOnBehalf, String note) {
    }

    /**
     * A parcel still to take off the vehicle: its order was cancelled (SCRUM-392) or the vehicle was called off under
     * control (SCRUM-474; then {@code reasonCode} is set). Locked until scanned off.
     */
    public record PendingUnload(UUID packageId, String labelCode,
                                @JsonInclude(JsonInclude.Include.NON_NULL) UUID shipmentId, String shipmentCode,
                                String reason, Instant requestedAt,
                                @JsonInclude(JsonInclude.Include.NON_NULL) String reasonCode) {
    }

    /**
     * @param taskId the fulfillment task its cartons were checked and labelled in
     * @param ridesWithShipmentIds WF-05 redelivery round 2 N2: the shipments this one leaves with - returned goods riding
     *                             with the next batch and that batch's shipments; empty when none
     */
    public record Shipment(UUID shipmentId, String code, UUID orderId, String orderNumber, UUID taskId, String status,
                           int packageCount, int loadedCount, List<Parcel> packages, List<UUID> ridesWithShipmentIds) {
    }

    /**
     * @param lpn          the carton's LPN; a loader scans the code on the shipping label, not this (LC-MA)
     * @param labelBarcode the code the shipping label carries, {@code <labelCode>-V<version>}; null while it has no label
     * @param needsRescan  on the vehicle, but its label was printed again since it was scanned
     * @param needsReprint labelled the old way: its label is printed again before it loads
     * @param loadedByName the display name of {@code loadedBy}, who scanned it onto the vehicle; null while not loaded
     *                     or if unknown
     */
    public record Parcel(UUID packageId, String labelCode, String lpn, BigDecimal weightKg, boolean loaded,
                         Instant loadedAt, UUID loadedBy, String loadedByName, String labelBarcode,
                         boolean needsRescan, boolean needsReprint) {
    }
}
