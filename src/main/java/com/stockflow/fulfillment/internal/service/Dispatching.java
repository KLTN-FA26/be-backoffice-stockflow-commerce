package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.CurrentUser;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Assignment and handover (SCRUM-288/292/293, SCRUM-392; kltn-docs 09 §4.2, XR-2): a load - the trip - is one vehicle
 * of a confirmed load plan at one warehouse - every order ships as a full truckload (09 BR-08, 2026-11-05). The
 * dispatcher assigns a vehicle and a driver of the company (BR-42, BR-49), prints the vehicle's document pack ({@link DocumentPackService}: a phiếu xuất kho per order, the manifest,
 * a delivery note per shipment, the loading sheet), ticks every document and confirms: nobody scans a parcel onto the
 * vehicle (decision 04/12/2026), the signatures are on the paper. The confirmation hands the shipments over - each
 * with all its parcels (BR-03) - and tells the order in the same transaction, so the order turns PARTIALLY_FULFILLED
 * or SHIPPED and a prepaid order not fully paid is refused (G3-Q4). Nothing is collected on delivery: there is no COD.
 * The scanning, "loading started" and controlled-cancel calls below are for the loads that were scanned before the
 * change and go with the removal of those endpoints.
 *
 * <p>Inside {@code internal}: only this module's web layer calls it. Every write locks the load's row first, then the
 * shipments' rows in id order, then (through {@code OrderService}) the orders': two dispatchers on one load queue up,
 * and the second sees what the first did. Every call is limited to the caller's warehouses ({@code OUT_OF_DATA_SCOPE}).
 * </p>
 */
public interface Dispatching {

    /** An order on a load: the orders of the shipments on its manifest. */
    record LoadOrder(UUID orderId, String orderNumber) { }

    /**
     * @param loadPlanId the load's plan (SCRUM-392), with its code and the vehicle's seq; null only for a load of the
     *                   parcel shipping that was removed
     * @param orders     the orders of the shipments on the load now (cancelled or taken-off shipments left out), each
     *                   once, by order number; empty when the manifest is
     */
    record LoadRow(UUID loadId, String code, UUID warehouseId, String status,
                   String vehiclePlate, String driverName, int shipmentCount, int packageCount,
                   int expectedPackageCount, Instant loadingStartedAt, Instant dispatchedAt, long version, UUID loadPlanId, String loadPlanCode,
                   Integer vehicleSeq, String waybillNo, String warehouseCode, String warehouseName,
                   List<LoadOrder> orders, AssignmentView assignment) {
        public LoadRow {
            orders = orders == null ? List.of() : List.copyOf(orders);
        }
    }

    /**
     * The vehicle and driver of the company on a trip (XR-2): the plate and the driver's name and phone as copied onto it
     * at the assignment (q2), who assigned them and when, the optional note. Null on a trip not assigned (PLANNED) and
     * on trips of before.
     */
    record AssignmentView(UUID vehicleId, String vehiclePlate, UUID driverUserId, String driverName, String driverPhone,
                          Instant assignedAt, UUID assignedBy, String assignedByName, String note) { }

    /**
     * A parcel still to take off a vehicle (SCRUM-392: its order was cancelled; SCRUM-474: its vehicle was called off
     * under control). {@code reasonCode} only for the second kind.
     */
    record PendingUnload(UUID packageId, String labelCode, UUID shipmentId, String shipmentCode, String reason,
                         Instant requestedAt, String reasonCode) { }

    /**
     * {@code loadedByName}: the display name of {@code loadedBy}, who scanned it onto the vehicle; null if unknown.
     * {@code labelBarcode}: the code its shipping label carries, {@code <label code>-V<version>} (null: no label);
     * {@code needsRescan}: on the vehicle, but its label was printed again since it was scanned; {@code needsReprint}:
     * labelled the old way, its label is printed again before it loads.
     */
    record LoadParcel(UUID packageId, String labelCode, String lpn, BigDecimal weightKg, boolean loaded, Instant loadedAt,
                      UUID loadedBy, String loadedByName, String labelBarcode, boolean needsRescan,
                      boolean needsReprint) { }

    /**
     * A shipment on the manifest.
     *
     * @param taskId the fulfillment task it was checked in: where its cartons' labels are reprinted
     */
    record LoadShipment(UUID shipmentId, String code, UUID orderId, String orderNumber, UUID taskId, String status,
                        int packageCount, int loadedCount, List<LoadParcel> packages,
                        List<UUID> ridesWithShipmentIds) { }

    record LoadDetail(UUID loadId, String code, UUID warehouseId, String warehouseName, String status,
                      String vehiclePlate, String driverName,
                      String driverPhone, Instant loadingStartedAt, UUID loadingStartedBy, Instant dispatchedAt,
                      UUID dispatchedBy, String dispatchedByName, String carrierRepresentative, String signatureRef,
                      String handoverNote, Instant cancelledAt, String cancelReason, int shipmentCount,
                      int expectedPackageCount, int loadedPackageCount, long version, List<LoadShipment> shipments, UUID loadPlanId, String loadPlanCode,
                      Integer vehicleSeq, String vehicleTypeCode, Instant bookedAt, UUID bookedBy,
                      Instant bookingCancelledAt, String bookingCancelReason, List<PendingUnload> pendingUnloads,
                      boolean carrierBookingToCancel, String cancelReasonCode, UUID replacementLoadId,
                      String replacementLoadCode, String waybillNo, List<HandoverWarning> handoverWarnings,
                      String loadingStartedByName, String bookedByName, String warehouseCode,
                      BookedPriceView bookedPrice, List<TrackingMilestoneView> trackingMilestones,
                      DocumentPack documentPack, List<String> missingForPack, String bookingNote,
                      VehicleView vehicle, AssignmentView assignment, CompletionView completion) {

        public LoadDetail {
            handoverWarnings = handoverWarnings == null ? List.of() : List.copyOf(handoverWarnings);
            trackingMilestones = trackingMilestones == null ? List.of() : List.copyOf(trackingMilestones);
            missingForPack = missingForPack == null ? List.of() : List.copyOf(missingForPack);
        }

        /** Without handover warnings: every answer but the start of loading. */
        public LoadDetail(UUID loadId, String code, UUID warehouseId, String warehouseName, String status,
                          String vehiclePlate, String driverName,
                          String driverPhone, Instant loadingStartedAt, UUID loadingStartedBy, Instant dispatchedAt,
                          UUID dispatchedBy, String dispatchedByName, String carrierRepresentative, String signatureRef,
                          String handoverNote, Instant cancelledAt, String cancelReason, int shipmentCount,
                          int expectedPackageCount, int loadedPackageCount, long version, List<LoadShipment> shipments,
                          UUID loadPlanId, String loadPlanCode, Integer vehicleSeq, String vehicleTypeCode,
                          Instant bookedAt, UUID bookedBy, Instant bookingCancelledAt, String bookingCancelReason,
                          List<PendingUnload> pendingUnloads, boolean carrierBookingToCancel, String cancelReasonCode,
                          UUID replacementLoadId, String replacementLoadCode, String waybillNo) {
            this(loadId, code, warehouseId, warehouseName, status, vehiclePlate, driverName,
                    driverPhone, loadingStartedAt, loadingStartedBy, dispatchedAt, dispatchedBy, dispatchedByName,
                    carrierRepresentative, signatureRef, handoverNote, cancelledAt, cancelReason, shipmentCount,
                    expectedPackageCount, loadedPackageCount, version, shipments, loadPlanId, loadPlanCode, vehicleSeq,
                    vehicleTypeCode, bookedAt, bookedBy, bookingCancelledAt, bookingCancelReason, pendingUnloads,
                    carrierBookingToCancel, cancelReasonCode, replacementLoadId, replacementLoadCode, waybillNo,
                    List.of(), null, null, null, null, List.of(), null, List.of(), null, null, null, null);
        }

        /** The same load with the warnings found for the orders on the vehicle. */
        public LoadDetail withHandoverWarnings(List<HandoverWarning> warnings) {
            return new LoadDetail(loadId, code, warehouseId, warehouseName, status, vehiclePlate,
                    driverName, driverPhone, loadingStartedAt, loadingStartedBy, dispatchedAt, dispatchedBy,
                    dispatchedByName, carrierRepresentative, signatureRef, handoverNote, cancelledAt, cancelReason,
                    shipmentCount, expectedPackageCount, loadedPackageCount, version, shipments, loadPlanId,
                    loadPlanCode, vehicleSeq, vehicleTypeCode, bookedAt, bookedBy, bookingCancelledAt,
                    bookingCancelReason, pendingUnloads, carrierBookingToCancel, cancelReasonCode, replacementLoadId,
                    replacementLoadCode, waybillNo, warnings, loadingStartedByName, bookedByName, warehouseCode,
                    bookedPrice, trackingMilestones, documentPack, missingForPack, bookingNote, vehicle, assignment,
                    completion);
        }
    }

    /**
     * "Về kho" (09 BR-55): when the trip came back, by whom, and whether the warehouse manager did it on the driver's
     * behalf (GT-16). Null while the trip is not COMPLETED.
     */
    record CompletionView(Instant completedAt, UUID completedBy, String completedByName, boolean onBehalf) { }

    /**
     * The vehicle the load plan put this load on, as the booking shows it (decision NC-1b): its type and the cargo box
     * the plan was calculated for - inside length, width and height in mm - and the payload in kg. They are the plan
     * vehicle's own copy; changing them is "Đổi loại xe" in the plan, never in the booking.
     */
    record VehicleView(UUID typeId, String typeCode, String typeName, String kind, int boxLengthMm, int boxWidthMm,
                       int boxHeightMm, BigDecimal maxPayloadKg) { }

    /**
     * The latest print of a vehicle's handover document pack (09 BR-37).
     *
     * @param current   the load still says what the paper says: no shipment, parcel, delivery address, driver, plate or
     *                  waybill number changed since it was printed. When false the handover is refused
     *                  ({@code LOAD_DOCUMENTS_OUTDATED}) until it is printed again
     * @param documents the documents of that print in page order: what the handover must tick
     */
    record DocumentPack(UUID printId, Instant printedAt, UUID printedBy, String printedByName, boolean current,
                        List<PackDocument> documents) {
        public DocumentPack {
            documents = documents == null ? List.of() : List.copyOf(documents);
        }
    }

    /**
     * One document of a print: {@code key} is what the handover sends back ({@code ISSUE_VOUCHER:<orderId>},
     * {@code MANIFEST}, {@code DELIVERY_NOTE:<shipmentId>}, {@code LOADING_SHEET}), {@code refCode} the number or code the
     * screen names it by.
     */
    record PackDocument(String key, String kind, String refCode) { }

    /**
     * What the load's booking cost (VC-11): the price agreed with the carrier, excluding VAT, and when it was recorded;
     * null while not booked, or booked before the price was recorded.
     */
    record BookedPriceView(BigDecimal price, Instant at) { }

    /**
     * A milestone of the trip's journey (09 §4.5, BR-51), in the order recorded: DEPARTED, ARRIVED (of
     * {@code shipmentId} / {@code shipmentCode}), RETURNED - tapped by the driver or entered on the driver's behalf
     * ({@code enteredOnBehalf}, with {@code note}, GT-16) - or PICKED_UP / IN_TRANSIT typed before (BR-36).
     *
     * @param carrierReportedAt on a milestone of before only: when the carrier said it happened
     * @param recordedAt        when it was tapped (the milestone's time), or typed (before)
     * @param recordedBy        who; null on the rows the carrier's webhook wrote before 2026-12-02
     */
    record TrackingMilestoneView(String milestone, Instant carrierReportedAt, Instant recordedAt, UUID recordedBy,
                                 String recordedByName, UUID shipmentId, String shipmentCode, boolean enteredOnBehalf,
                                 String note) { }

    /**
     * A milestone the warehouse manager enters on the driver's behalf (GT-16): DEPARTED, ARRIVED (of
     * {@code shipmentId}) or RETURNED ("Về kho"), with why, against the trip's version.
     */
    record TrackingMilestoneEntry(String milestone, UUID shipmentId, String note, Long version) { }

    /**
     * 4B-8 (kltn-docs 08 BR-11, 17 §4.4 step 17, 09 BR-18): an order on the vehicle whose goods may not leave yet, found
     * on every read of an assigned vehicle (decision 04/12/2026: there is no "start loading" any more) - the handover
     * will refuse the vehicle until the order may leave.
     *
     * @param reasonCode  the first of {@code reasonCodes} (ORDER_BALANCE_NOT_PAID, ORDER_ON_HOLD, ...)
     * @param reasonCodes every reason the order's goods may not leave now, the same list the handover's refusal gives
     *                    (09 section 4.2 step 7: the money owed before delivery is warned at loading start; the delivery window start is
     *                    not checked, owner decision 02/12/2026 evening)
     */
    record HandoverWarning(UUID orderId, String orderNumber, String reasonCode, List<String> reasonCodes,
                           java.math.BigDecimal amountDue, String currency, Integer deliveryBatchSeq,
                           java.time.LocalDate windowStart) {
        public HandoverWarning {
            reasonCodes = reasonCodes == null || reasonCodes.isEmpty() ? List.of(reasonCode) : List.copyOf(reasonCodes);
        }
    }

    /**
     * The answer to the controlled cancel of one vehicle: the load, now CANCELLED, and the PLANNED load that took its
     * place with the same layout (null when the vehicle was called off before and nothing replaced it).
     */
    record ControlledCancelResult(LoadDetail cancelled, LoadDetail replacement) { }

    /**
     * The printable manifest (09 §3 Output "Biên bản bàn giao"): what both sides sign.
     *
     * @param vehicle the plan vehicle's type, cargo box and payload as the booking shows them; null for a load of no plan
     */
    record Manifest(String loadCode, String status, String warehouseName, String warehouseAddress,
                    String vehiclePlate, String driverName, String driverPhone, String carrierRepresentative,
                    String signatureRef,
                    String handoverNote, Instant dispatchedAt, String dispatchedByName, List<ManifestShipment> shipments,
                    int shipmentCount, int packageCount, BigDecimal totalWeightKg, Instant printedAt,
                    String loadPlanCode, Integer vehicleSeq, String vehicleTypeCode, String waybillNo,
                    VehicleView vehicle) {

        /** Without the vehicle's type and box. */
        public Manifest(String loadCode, String status, String warehouseName, String warehouseAddress,
                        String vehiclePlate, String driverName, String driverPhone, String carrierRepresentative,
                        String signatureRef, String handoverNote, Instant dispatchedAt, String dispatchedByName,
                        List<ManifestShipment> shipments, int shipmentCount, int packageCount,
                        BigDecimal totalWeightKg, Instant printedAt, String loadPlanCode, Integer vehicleSeq,
                        String vehicleTypeCode, String waybillNo) {
            this(loadCode, status, warehouseName, warehouseAddress, vehiclePlate, driverName, driverPhone,
                    carrierRepresentative, signatureRef, handoverNote, dispatchedAt, dispatchedByName, shipments,
                    shipmentCount, packageCount, totalWeightKg, printedAt, loadPlanCode, vehicleSeq, vehicleTypeCode,
                    waybillNo, null);
        }
    }

    /**
     * @param customerId the order's customer: the papers name the company the goods are for
     */
    record ManifestShipment(String shipmentCode, String orderNumber, String recipientName, String recipientPhone,
                            String deliveryAddress, int packageCount, BigDecimal weightKg,
                            List<ManifestParcel> packages, UUID customerId) {

        /** Without the customer. */
        public ManifestShipment(String shipmentCode, String orderNumber, String recipientName, String recipientPhone,
                                String deliveryAddress, int packageCount, BigDecimal weightKg,
                                List<ManifestParcel> packages) {
            this(shipmentCode, orderNumber, recipientName, recipientPhone, deliveryAddress, packageCount, weightKg,
                    packages, null);
        }
    }

    /**
     * @param labelBarcode the code its label carries, {@code <label code>-V<version>}; null while it has no label
     * @param sku          what the carton holds (one SKU, whole); null for a parcel that records no contents
     * @param units        the pieces in it
     * @param loaded       scanned onto the vehicle: only a load scanned before 04/12/2026 has any
     */
    record ManifestParcel(String labelCode, String labelBarcode, String lpn, String sku, int units,
                          BigDecimal weightKg, BigDecimal lengthCm, BigDecimal widthCm, BigDecimal heightCm,
                          boolean loaded) { }

    /**
     * The warehouse confirms the handover of a vehicle (09 §4.2 step 8, decision XUAT4-TICK 04/12/2026).
     *
     * @param version            the load's version as the dispatcher saw it
     * @param printId            the print of the document pack that was ticked: it must be the latest and current
     * @param confirmedDocuments the keys of every document of that print, ticked - all of them, no more
     */
    record Handover(Long version, UUID printId, java.util.Collection<String> confirmedDocuments, String note) { }

    /**
     * The vehicle and driver picked for a trip (09 BR-42): ids of the company's vehicle and of the driver's account, an
     * optional note, and the trip's version as the dispatcher saw it.
     */
    record AssignmentRequest(UUID vehicleId, UUID driverUserId, String note, Long version) { }

    /** Why the trip loses its vehicle and driver (required), and its version as the dispatcher saw it. */
    record UnassignmentRequest(String reason, Long version) { }

    /**
     * What the assignment form offers (09 BR-42): the plan vehicle's type, cargo box and payload, read-only, and the
     * vehicles and drivers that may be picked - a candidate on another trip not back yet comes with that trip
     * ({@code busyLoadId}, {@code busyLoadCode}) and cannot be picked.
     */
    record AssignmentOptions(VehicleView vehicleType, List<VehicleOption> vehicles, List<DriverOption> drivers) { }

    record VehicleOption(UUID vehicleId, String plate, String status, UUID busyLoadId, String busyLoadCode) { }

    record DriverOption(UUID userId, String name, String phone, String licenseClass, UUID busyLoadId,
                        String busyLoadCode) { }

    /** One assignment or unassignment of the trip (09 BR-49), newest first. */
    record AssignmentEntry(UUID id, String action, UUID vehicleId, String vehiclePlate, UUID driverUserId,
                           String driverName, String driverPhone, String note, String reason, UUID actedBy,
                           String actedByName, Instant actedAt) { }

    /** A shipment taken off an assigned vehicle ({@link #removeShipments}). */
    record ShipmentRemoval(Long expectedVersion, java.util.Collection<UUID> shipmentIds, String note) { }

    /**
     * Loads of the caller's warehouses, changed last first; filters optional ({@code search}: trip code - one in the
     * system's layout must carry its check digit - plate, driver's name, waybill number of before, the load plan's code, the number of an order on the load or the code of a shipment on it - the last two
     * among the shipments on the manifest now, cancelled ones left out).
     *
     * @throws com.stockflow.common.error.BusinessException {@code UNSUPPORTED_PARAMETER} for an unknown status
     */
    PageResponse<LoadRow> list(UUID warehouseId, String status, String search, int page, int size);

    /** @throws com.stockflow.common.error.BusinessException {@code LOAD_NOT_FOUND}; {@code OUT_OF_DATA_SCOPE} */
    LoadDetail get(UUID loadId);

    /**
     * One parcel scanned onto the vehicle by its label code. The same {@code scanId} again answers as before, whatever
     * happened since; another scan id of a parcel already loaded here changes nothing.
     *
     * @throws com.stockflow.common.error.BusinessException {@code PACKAGE_NOT_FOUND}, {@code PACKAGE_NOT_READY},
     *         {@code PACKAGE_ALREADY_LOADED}, {@code PACKAGE_NOT_IN_LOAD}, {@code INVALID_LOAD_TRANSITION},
     *         {@code LOAD_SCAN_ID_CONFLICT}
     */
    LoadDetail scan(UUID loadId, UUID scanId, String packageCode, CurrentUser actor);

    /** Takes a scanned parcel off the vehicle again before the handover. Not loaded here: nothing changes. */
    LoadDetail unscan(UUID loadId, UUID packageId, CurrentUser actor);

    /**
     * The documents are confirmed: DISPATCHED; every shipment on it HANDED_OVER; the orders move (PARTIALLY_FULFILLED /
     * SHIPPED). One transaction, all or nothing: the checks of a vehicle that is not loaded by scanning (partial
     * shipment, left-behind parcels split into a new shipment, what {@code startLoading} did) run here too, and one
     * shipment the order refuses (unpaid, on hold) refuses the handover, naming it. Already dispatched: answered as it
     * is. An ASSIGNED trip and one that was LOADING before the change are handed over the same way; the driver of an
     * assigned trip is checked again (the account may have lost the warehouse since).
     *
     * @throws com.stockflow.common.error.BusinessException {@code INVALID_LOAD_TRANSITION}, {@code OPTIMISTIC_LOCK}
     *         (the load changed since {@code version}), {@code LOAD_UNLOAD_PENDING}, {@code LOAD_WAYBILL_MISSING},
     *         {@code LOAD_DRIVER_MISSING}, {@code LOAD_PLATE_MISSING} (a LOADING trip of before),
     *         {@code LOAD_NOT_ASSIGNED}, {@code LOAD_DRIVER_NOT_ELIGIBLE}, {@code LOAD_EMPTY},
     *         {@code LOAD_DOCUMENTS_NOT_PRINTED}, {@code LOAD_DOCUMENTS_OUTDATED}, {@code LOAD_DOCUMENTS_NOT_CONFIRMED},
     *         {@code LABEL_REPRINT_NEEDED}, {@code ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED}, {@code ORDER_BALANCE_NOT_PAID}
     *         / {@code LOAD_HANDOVER_BLOCKED}, {@code ORDER_INVALID_TRANSITION}, {@code ORDER_CANCELLED}
     */
    LoadDetail handOver(UUID loadId, Handover handover, CurrentUser actor);

    /** The manifest to print: shipments, parcels, recipients. */
    Manifest manifest(UUID loadId);

    // ---- the vehicle and driver of the company (09 §4.2 step 6, BR-42, BR-49; XR-2) ---------------------------------

    /**
     * What the assignment form offers for the trip: the vehicles of its warehouse of the plan vehicle's type and
     * AVAILABLE, the drivers with an ACTIVE profile there and an account still active and assigned to it; those on
     * another trip ASSIGNED or DISPATCHED marked busy with that trip.
     *
     * @throws com.stockflow.common.error.BusinessException {@code LOAD_NOT_FOUND}; {@code OUT_OF_DATA_SCOPE}
     */
    AssignmentOptions assignmentOptions(UUID loadId);

    /**
     * A vehicle and a driver of the warehouse for a trip of a confirmed plan: PLANNED → ASSIGNED, the plate and the
     * driver's name and phone copied onto it (q2). An ASSIGNED trip given another vehicle or driver is assigned again
     * (its document pack is then outdated, BR-37). The same again changes nothing. Recorded in the trip's history.
     *
     * @throws com.stockflow.common.error.BusinessException {@code LOAD_NOT_FOUND}; {@code OUT_OF_DATA_SCOPE};
     *         {@code OPTIMISTIC_LOCK}; {@code INVALID_LOAD_TRANSITION} (not PLANNED or ASSIGNED);
     *         {@code INVALID_LOAD_PLAN_TRANSITION} (plan not CONFIRMED); {@code LOAD_VEHICLE_NOT_ELIGIBLE};
     *         {@code LOAD_VEHICLE_BUSY}; {@code LOAD_DRIVER_NOT_ELIGIBLE}; {@code LOAD_DRIVER_BUSY};
     *         {@code VALIDATION_FAILED}
     */
    LoadDetail assign(UUID loadId, AssignmentRequest request, CurrentUser actor);

    /**
     * The trip loses its vehicle and driver before the handover, with the reason: ASSIGNED → PLANNED. PLANNED already:
     * answered as it is.
     *
     * @throws com.stockflow.common.error.BusinessException {@code LOAD_NOT_FOUND}; {@code OUT_OF_DATA_SCOPE};
     *         {@code OPTIMISTIC_LOCK}; {@code INVALID_LOAD_TRANSITION}; {@code VALIDATION_FAILED} (no reason)
     */
    LoadDetail unassign(UUID loadId, UnassignmentRequest request, CurrentUser actor);

    /** The trip's assignments and unassignments, newest first. */
    List<AssignmentEntry> assignments(UUID loadId);

    // ---- loading of before and the controlled cancel (SCRUM-392; 09 §4.2 step 5, BR-14, BR-15) ---------------------

    /**
     * A milestone of the trip's journey entered by the warehouse manager on the driver's behalf (09 §4.5, BR-51, BR-55,
     * GT-16): the same rules as the driver's app ({@code TripJourneys}), recorded {@code enteredOnBehalf} by the caller,
     * with the note. RETURNED completes the trip - also one that left before vehicles were assigned and has no driver
     * on the app (q3 of P4: DEPARTED on its behalf first). Append-only; a milestone moves no shipment or order.
     *
     * @throws com.stockflow.common.error.BusinessException {@code LOAD_NOT_FOUND}; {@code OUT_OF_DATA_SCOPE};
     *         {@code VALIDATION_FAILED} (PICKED_UP / IN_TRANSIT or an unknown milestone, ARRIVED without a shipment,
     *         no note); {@code TRACKING_MILESTONE_ALREADY_RECORDED}; {@code OPTIMISTIC_LOCK};
     *         {@code TRACKING_MILESTONE_LOAD_NOT_DISPATCHED}; {@code TRIP_NOT_DEPARTED}; {@code SHIPMENT_NOT_ON_TRIP};
     *         {@code SHIPMENT_ALREADY_SETTLED}; {@code TRIP_SHIPMENTS_PENDING}
     */
    LoadDetail recordTrackingMilestone(UUID loadId, TrackingMilestoneEntry entry, CurrentUser actor);

    /** The booked vehicle arrived: LOADING (BR-14: the plan is locked from now on). */
    LoadDetail startLoading(UUID loadId, CurrentUser actor);

    /**
     * A parcel of a cancelled order was taken off the vehicle (scanned off). With nothing left to carry, the vehicle is
     * called off and the plan DISPATCHED if every other vehicle left.
     *
     * @throws com.stockflow.common.error.BusinessException {@code PACKAGE_NOT_FOUND}, {@code PACKAGE_NOT_IN_LOAD}
     */
    LoadDetail unload(UUID loadId, String packageCode, CurrentUser actor);

    // ---- controlled unload after loading started (SCRUM-474 UNLOAD-DESIGN; 09 BR-14) ---------------------------------

    /**
     * Calls off ONE vehicle that is being loaded (a broken or wrong truck), under control: its load is CANCELLED at once
     * with the reason, its scanned parcels stay locked until each is scanned off ({@link #unload}) or confirmed off
     * ({@link #overrideUnload}), and a new PLANNED load with the same manifest takes its place so another truck can be
     * booked. The plan and its other vehicles carry on. Cancelled already: answered as it is.
     *
     * <p>{@code removedShipmentIds} (09 §4.2 step 9, BR-14; decided 2026-11-05): shipments of its manifest to take off
     * with it - damaged, or an order's installment before delivery unpaid. Their parcels leave the plan
     * ({@code REMOVED_FROM_VEHICLE}) and wait at the dispatch area once scanned off; the new load carries the rest on
     * a layout recalculated for this vehicle alone, and there is no new load when nothing is left.</p>
     *
     * @throws com.stockflow.common.error.BusinessException {@code LOAD_NOT_FOUND}; {@code INVALID_LOAD_TRANSITION}
     *         (not LOADING); {@code INVALID_LOAD_PLAN_TRANSITION}; {@code VALIDATION_FAILED} (also a shipment not on
     *         the manifest); {@code LOAD_REMOVAL_SPLITS_SHIPMENT}; {@code LOAD_PLAN_RELAYOUT_INCOMPLETE};
     *         {@code ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED}; {@code OPTIMISTIC_LOCK}
     */
    ControlledCancelResult cancelControlled(UUID loadId, com.stockflow.fulfillment.internal.domain.UnloadReasonCode code,
                                            String note, java.util.Collection<UUID> removedShipmentIds,
                                            CurrentUser actor);

    /**
     * <b>"Gỡ lô khỏi xe"</b> (decision XUAT5-GOLO 04/12/2026; 09 BR-40): takes shipments off an assigned vehicle of a
     * confirmed plan before its handover, without calling the vehicle off. Each shipment leaves the vehicle and the plan
     * ({@code REMOVED_FROM_VEHICLE}); its cartons wait at the dispatch area for another plan; only this vehicle is laid
     * out again; the assignment and the status stay; the document pack becomes outdated (its parcels changed).
     *
     * <p>Built from the pieces of the controlled cancel: the kept parcels are laid out again with no transaction open
     * (SOLVER-TX), and the writes follow in a second transaction that checks the load and the plan did not change meanwhile
     * ({@code OPTIMISTIC_LOCK}).</p>
     *
     * @throws com.stockflow.common.error.BusinessException {@code LOAD_NOT_FOUND}; {@code LOAD_NOT_ASSIGNED} (PLANNED);
     *         {@code INVALID_LOAD_TRANSITION} (left or cancelled); {@code INVALID_LOAD_PLAN_TRANSITION}; {@code VALIDATION_FAILED} (a shipment not on the
     *         manifest, or every shipment of it); {@code LOAD_REMOVAL_SPLITS_SHIPMENT}; {@code OPTIMISTIC_LOCK};
     *         {@code LOAD_PLAN_RELAYOUT_INCOMPLETE}; {@code ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED}
     */
    LoadDetail removeShipments(UUID loadId, ShipmentRemoval removal, CurrentUser actor);

    /**
     * SCRUM-474 UNLOAD-DROP: drops a vehicle that has not loaded - its load still PLANNED, no truck booked - from its
     * confirmed plan, when every other vehicle of the plan already left. Its load is CANCELLED with the reason code and
     * the note (required); the vehicle leaves the plan and the parcels placed on it wait for a new plan (nothing was
     * scanned, so nothing is locked); the plan is DISPATCHED. Dropped already: answered as it is.
     *
     * @throws com.stockflow.common.error.BusinessException {@code LOAD_NOT_FOUND}; {@code INVALID_LOAD_TRANSITION} (not
     *         PLANNED); {@code INVALID_LOAD_PLAN_TRANSITION}; {@code LOAD_PLAN_OTHER_VEHICLES_NOT_LEFT};
     *         {@code LOAD_PLAN_VEHICLE_SHARES_ORDER}; {@code VALIDATION_FAILED}
     */
    LoadDetail removeFromPlan(UUID loadId, com.stockflow.fulfillment.internal.domain.UnloadReasonCode code, String note,
                              CurrentUser actor);

    /**
     * A parcel still to unload is confirmed off the vehicle without a scan (its label is damaged): who, when and the
     * note stay on record. Needs the controlled-cancellation permission, a warehouse manager's.
     *
     * @throws com.stockflow.common.error.BusinessException {@code PACKAGE_NOT_FOUND}, {@code PACKAGE_NOT_IN_LOAD}
     */
    LoadDetail overrideUnload(UUID loadId, UUID packageId, String note, CurrentUser actor);
}
