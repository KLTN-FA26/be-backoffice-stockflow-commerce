package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.CurrentUser;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Booking and handover (SCRUM-288/292/293, SCRUM-392; kltn-docs 09 §4.2): a load is one vehicle of a confirmed load
 * plan at one warehouse - every order ships as a full truckload (09 BR-08, 2026-11-05). The dispatcher books the
 * vehicle, prints the vehicle's document pack ({@link DocumentPackService}: a phiếu xuất kho per order, the manifest,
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
                   List<LoadOrder> orders) {
        public LoadRow {
            orders = orders == null ? List.of() : List.copyOf(orders);
        }
    }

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
                      VehicleView vehicle) {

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
                    List.of(), null, null, null, null, List.of(), null, List.of(), null, null);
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
                    bookedPrice, trackingMilestones, documentPack, missingForPack, bookingNote, vehicle);
        }
    }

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
     * A milestone of the vehicle's journey the warehouse manager recorded (09 §4.5, decision 2026-12-02), oldest first.
     *
     * @param reportedAt     when the carrier said it happened
     * @param recordedBy     who typed it; null on the rows the carrier's webhook wrote before 2026-12-02
     */
    record TrackingMilestoneView(String milestone, Instant reportedAt, Instant recordedAt, UUID recordedBy,
                                 String recordedByName) { }

    /** A milestone to record: PICKED_UP or IN_TRANSIT, at the time the carrier gave. */
    record TrackingMilestoneEntry(String milestone, Instant reportedAt) { }

    /**
     * 4B-8 (kltn-docs 08 BR-11, 17 §4.4 step 17, 09 BR-18): an order on the vehicle whose goods may not leave yet, found
     * on every read of a booked vehicle (decision 04/12/2026: there is no "start loading" any more) - the handover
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
     * A load plan's vehicle booked outside the system and recorded here (09 §4.2 step 6; decisions NC-1, NC-2): no
     * carrier is named. The plate, the driver's name and phone and the agreed price are required; the note is optional.
     * The waybill number is not here: the system makes it.
     *
     * @param agreedPrice the price agreed for the vehicle, whole VND excluding VAT (VC-11, O-8)
     */
    record Booking(String vehiclePlate, String driverName, String driverPhone, BigDecimal agreedPrice, String note) { }

    /**
     * The driver of a booked or loading vehicle, typed by the dispatcher (WF4-DRIVER; 09 §4.2 steps 6 and 8).
     *
     * @param driverName  required
     * @param driverPhone null keeps the phone the load has
     */
    record DriverEntry(String driverName, String driverPhone) { }

    /**
     * The warehouse confirms the handover of a vehicle (09 §4.2 step 8, decision XUAT4-TICK 04/12/2026).
     *
     * @param version            the load's version as the dispatcher saw it
     * @param printId            the print of the document pack that was ticked: it must be the latest and current
     * @param confirmedDocuments the keys of every document of that print, ticked - all of them, no more
     */
    record Handover(Long version, UUID printId, java.util.Collection<String> confirmedDocuments, String note) { }

    /** A shipment taken off a booked vehicle ({@link #removeShipments}). */
    record ShipmentRemoval(Long expectedVersion, java.util.Collection<UUID> shipmentIds, String note) { }

    /**
     * Loads of the caller's warehouses, changed last first; filters optional ({@code search}: load code, plate, waybill
     * number, the load plan's code, the number of an order on the load or the code of a shipment on it - the last two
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
     * is. A booked vehicle and one that was LOADING before the change are handed over the same way.
     *
     * @throws com.stockflow.common.error.BusinessException {@code INVALID_LOAD_TRANSITION}, {@code OPTIMISTIC_LOCK}
     *         (the load changed since {@code version}), {@code LOAD_UNLOAD_PENDING}, {@code LOAD_WAYBILL_MISSING},
     *         {@code LOAD_DRIVER_MISSING}, {@code LOAD_PLATE_MISSING}, {@code LOAD_EMPTY},
     *         {@code LOAD_DOCUMENTS_NOT_PRINTED}, {@code LOAD_DOCUMENTS_OUTDATED}, {@code LOAD_DOCUMENTS_NOT_CONFIRMED},
     *         {@code LABEL_REPRINT_NEEDED}, {@code ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED}, {@code ORDER_BALANCE_NOT_PAID}
     *         / {@code LOAD_HANDOVER_BLOCKED}, {@code ORDER_INVALID_TRANSITION}, {@code ORDER_CANCELLED}
     */
    LoadDetail handOver(UUID loadId, Handover handover, CurrentUser actor);

    /** The manifest to print: shipments, parcels, recipients. */
    Manifest manifest(UUID loadId);

    // ---- the vehicle's booking, loading and controlled cancel (SCRUM-392; 09 §4.2 step 5, BR-14, BR-15) ----------

    /**
     * A confirmed plan's vehicle booked outside the system: PLANNED → VEHICLE_BOOKED; again before loading, the
     * booking's details are replaced. The system makes the waybill number here (once: a vehicle booked again keeps it),
     * {@code <company>-<warehouse prefix>-<YYMMDD>-<sequence>-<check digit>}; nobody types it.
     *
     * <p>VC-11: the price agreed, excluding VAT (O-8), is required and recorded on the load; booked again, it is
     * replaced. Every vehicle is booked outside the system and declared by hand (decision 2026-12-02).</p>
     *
     * @throws com.stockflow.common.error.BusinessException {@code INVALID_LOAD_TRANSITION} (loading started),
     *         {@code INVALID_LOAD_PLAN_TRANSITION} (the plan is not CONFIRMED), {@code WAYBILL_DUPLICATE},
     *         {@code VALIDATION_FAILED} (no agreed price)
     */
    LoadDetail book(UUID loadId, Booking booking, CurrentUser actor);

    /** What {@link #bookInBatch} answers: the waybill number the load has now, and whether the booking changed it. */
    record BookedLoad(String waybillNo, boolean changed) { }

    /**
     * {@link #book} for a file of bookings (one transaction for the whole file): the same rules and locks, the answer
     * only what a line records. A refusal throws, as {@link #book} does - the import checks its lines first, so a line
     * that would be refused is not sent here.
     */
    BookedLoad bookInBatch(UUID loadId, Booking booking, CurrentUser actor);

    /**
     * The booking fell through before loading: back to PLANNED with the reason, the vehicle, price, note and waybill
     * number cleared (the cancelled booking keeps the number, in load_booking_cancellation); {@code INVALID_LOAD_TRANSITION} once loading. The vehicle
     * booked outside the system is cancelled there by the warehouse.
     */
    LoadDetail cancelBooking(UUID loadId, String reason, CurrentUser actor);

    // ---- the waybill number (3-2; 09 §4.4, BR-23, BR-24) --------------------------------------------------------------

    /**
     * Records the driver's name (and phone) on a booked or loading load, when the driver is named after the
     * booking (a vehicle booked before the booking asked for it); without one the handover is refused ({@code LOAD_DRIVER_MISSING}). Only the driver changes, never the
     * waybill number. The same values again change nothing. Who and when are in the audit log, as for every dispatch
     * call.
     *
     * @throws com.stockflow.common.error.BusinessException {@code LOAD_NOT_FOUND}; {@code OUT_OF_DATA_SCOPE};
     *         {@code INVALID_LOAD_TRANSITION} (no vehicle booked, cancelled, or the vehicle left: the driver is on the
     *         signed manifest); {@code VALIDATION_FAILED} (blank name)
     */
    LoadDetail recordDriver(UUID loadId, DriverEntry entry, CurrentUser actor);

    /**
     * A milestone of the vehicle's journey the carrier told the warehouse about outside the system (09 §4.5, decision
     * 2026-12-02): PICKED_UP or IN_TRANSIT, at most once each per load, on a load that left (DISPATCHED), at a time not
     * before it left and not in the future. Append-only; it moves neither the shipments nor the orders.
     *
     * @throws com.stockflow.common.error.BusinessException {@code LOAD_NOT_FOUND}; {@code OUT_OF_DATA_SCOPE};
     *         {@code VALIDATION_FAILED} (unknown milestone, a time before the departure or in the future);
     *         {@code TRACKING_MILESTONE_LOAD_NOT_DISPATCHED}; {@code TRACKING_MILESTONE_ALREADY_RECORDED}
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
     * <b>"Gỡ lô khỏi xe"</b> (decision XUAT5-GOLO 04/12/2026; 09 BR-40): takes shipments off a booked vehicle of a
     * confirmed plan before its handover, without calling the vehicle off. Each shipment leaves the vehicle and the plan
     * ({@code REMOVED_FROM_VEHICLE}); its cartons wait at the dispatch area for another plan; only this vehicle is laid
     * out again; the booking and the status stay; the document pack becomes outdated (its parcels changed).
     *
     * <p>Built from the pieces of the controlled cancel: the kept parcels are laid out again with no transaction open
     * (SOLVER-TX), and the writes follow in a second transaction that checks the load and the plan did not change meanwhile
     * ({@code OPTIMISTIC_LOCK}).</p>
     *
     * @throws com.stockflow.common.error.BusinessException {@code LOAD_NOT_FOUND}; {@code INVALID_LOAD_TRANSITION} (not
     *         VEHICLE_BOOKED); {@code INVALID_LOAD_PLAN_TRANSITION}; {@code VALIDATION_FAILED} (a shipment not on the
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
