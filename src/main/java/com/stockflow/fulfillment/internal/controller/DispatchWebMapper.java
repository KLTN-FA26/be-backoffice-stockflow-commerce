package com.stockflow.fulfillment.internal.controller;

import com.stockflow.fulfillment.internal.controller.dto.AssignedDriverResponse;
import com.stockflow.fulfillment.internal.controller.dto.AssignedVehicleResponse;
import com.stockflow.fulfillment.internal.controller.dto.AssignmentOptionsResponse;
import com.stockflow.fulfillment.internal.controller.dto.ControlledCancelResponse;
import com.stockflow.fulfillment.internal.controller.dto.LoadAssignmentResponse;
import com.stockflow.fulfillment.internal.controller.dto.LoadOrderResponse;
import com.stockflow.fulfillment.internal.controller.dto.LoadResponse;
import com.stockflow.fulfillment.internal.controller.dto.LoadRowResponse;
import com.stockflow.fulfillment.internal.controller.dto.LoadScanPreviewResponse;
import com.stockflow.fulfillment.internal.controller.dto.ManifestResponse;
import com.stockflow.fulfillment.internal.controller.dto.ShipmentResponse;
import com.stockflow.fulfillment.internal.controller.dto.ShipmentRowResponse;
import com.stockflow.fulfillment.internal.service.Dispatching;
import com.stockflow.fulfillment.internal.service.LoadScanPreviews;
import com.stockflow.fulfillment.internal.service.Shipments;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;

/** Loads, manifests and shipments to their wire format (G4-2a). */
@Component
class DispatchWebMapper {

    private final com.stockflow.fulfillment.internal.service.DeliveryRecords deliveries;
    private final com.stockflow.fulfillment.internal.service.DeliveryOutcomeEvidence evidence;

    DispatchWebMapper(com.stockflow.fulfillment.internal.service.DeliveryRecords deliveries,
                      com.stockflow.fulfillment.internal.service.DeliveryOutcomeEvidence evidence) {
        this.deliveries = deliveries;
        this.evidence = evidence;
    }

    LoadRowResponse toResponse(Dispatching.LoadRow r) {
        return new LoadRowResponse(r.loadId(), r.code(), r.warehouseId(), r.status(),
                r.vehiclePlate(), r.driverName(), r.shipmentCount(), r.packageCount(), r.expectedPackageCount(),
                r.loadingStartedAt(), r.dispatchedAt(), r.version(), r.loadPlanId(), r.loadPlanCode(), r.vehicleSeq(),
                r.waybillNo(), r.warehouseCode(), r.warehouseName(),
                r.orders().stream().map(o -> new LoadOrderResponse(o.orderId(), o.orderNumber())).toList(),
                assignedVehicle(r.assignment()), assignedDriver(r.assignment()),
                r.assignment() == null ? null : r.assignment().assignedAt(),
                r.assignment() == null ? null : r.assignment().assignedBy(),
                r.assignment() == null ? null : r.assignment().assignedByName(),
                r.assignment() == null ? null : r.assignment().note());
    }

    private static AssignedVehicleResponse assignedVehicle(Dispatching.AssignmentView a) {
        return a == null ? null : new AssignedVehicleResponse(a.vehicleId(), a.vehiclePlate());
    }

    private static AssignedDriverResponse assignedDriver(Dispatching.AssignmentView a) {
        return a == null ? null : new AssignedDriverResponse(a.driverUserId(), a.driverName(), a.driverPhone());
    }

    AssignmentOptionsResponse toResponse(Dispatching.AssignmentOptions o) {
        Dispatching.VehicleView t = o.vehicleType();
        return new AssignmentOptionsResponse(t == null ? null : new AssignmentOptionsResponse.VehicleType(t.typeId(),
                t.typeCode(), t.typeName(), t.kind(), t.boxLengthMm(), t.boxWidthMm(), t.boxHeightMm(),
                t.maxPayloadKg()),
                o.vehicles().stream().map(v -> new AssignmentOptionsResponse.VehicleOption(v.vehicleId(), v.plate(),
                        v.status(), v.busyLoadId(), v.busyLoadCode())).toList(),
                o.drivers().stream().map(d -> new AssignmentOptionsResponse.DriverOption(d.userId(), d.name(),
                        d.phone(), d.licenseClass(), d.busyLoadId(), d.busyLoadCode())).toList());
    }

    LoadAssignmentResponse toResponse(Dispatching.AssignmentEntry e) {
        return new LoadAssignmentResponse(e.id(), e.action(), e.vehicleId(), e.vehiclePlate(), e.driverUserId(),
                e.driverName(), e.driverPhone(), e.note(), e.reason(), e.actedBy(), e.actedByName(), e.actedAt());
    }

    LoadResponse toResponse(Dispatching.LoadDetail d) {
        Dispatching.BookedPriceView price = d.bookedPrice();
        return new LoadResponse(d.loadId(), d.code(), d.warehouseId(), d.warehouseName(), d.status(),
                d.vehiclePlate(), d.driverName(), d.driverPhone(),
                d.loadingStartedAt(), d.loadingStartedBy(), d.dispatchedAt(), d.dispatchedBy(), d.dispatchedByName(),
                d.carrierRepresentative(), d.signatureRef(), d.handoverNote(), d.cancelledAt(), d.cancelReason(),
                d.shipmentCount(), d.expectedPackageCount(), d.loadedPackageCount(),
                d.version(), d.shipments().stream().map(s -> new LoadResponse.Shipment(s.shipmentId(), s.code(),
                        s.orderId(), s.orderNumber(), s.taskId(), s.status(), s.packageCount(), s.loadedCount(),
                        s.packages().stream().map(p -> new LoadResponse.Parcel(
                                p.packageId(), p.labelCode(), p.lpn(), p.weightKg(), p.loaded(), p.loadedAt(), p.loadedBy(),
                                p.loadedByName(), p.labelBarcode(), p.needsRescan(), p.needsReprint()))
                        .toList(), s.ridesWithShipmentIds())).toList(), d.loadPlanId(), d.loadPlanCode(), d.vehicleSeq(),
                d.vehicleTypeCode(),
                d.bookedAt(), d.bookedBy(), d.bookingCancelledAt(), d.bookingCancelReason(),
                d.pendingUnloads().stream().map(u -> new LoadResponse.PendingUnload(u.packageId(), u.labelCode(),
                        u.shipmentId(), u.shipmentCode(), u.reason(), u.requestedAt(), u.reasonCode())).toList(),
                d.carrierBookingToCancel(), d.cancelReasonCode(), d.replacementLoadId(), d.replacementLoadCode(),
                d.waybillNo(),
                d.handoverWarnings().stream().map(w -> new LoadResponse.HandoverWarning(w.orderId(), w.orderNumber(),
                        w.reasonCode(), w.reasonCodes(), w.amountDue(), w.currency(), w.deliveryBatchSeq(),
                        w.windowStart())).toList(), d.loadingStartedByName(), d.bookedByName(), d.warehouseCode(),
                price == null ? null : price.price(), price == null ? null : price.at(),
                d.trackingMilestones().stream().map(m -> new LoadResponse.TrackingMilestone(m.milestone(),
                        m.carrierReportedAt(), m.carrierReportedAt(), m.recordedAt(), m.recordedBy(),
                        m.recordedByName(), m.shipmentId(), m.shipmentCode(), m.enteredOnBehalf(), m.note())).toList(),
                ordersOf(d.shipments()), pack(d.documentPack()), d.missingForPack(), d.bookingNote(), vehicle(d.vehicle()),
                assignedVehicle(d.assignment()), assignedDriver(d.assignment()),
                d.assignment() == null ? null : d.assignment().assignedAt(),
                d.assignment() == null ? null : d.assignment().assignedBy(),
                d.assignment() == null ? null : d.assignment().assignedByName(),
                d.assignment() == null ? null : d.assignment().note(),
                d.completion() == null ? null : d.completion().completedAt(),
                d.completion() == null ? null : d.completion().completedByName(),
                d.completion() != null && d.completion().onBehalf(),
                deliveries.incidentsOf(d.loadId()).stream().map(i -> new LoadResponse.Incident(i.incidentId(),
                        i.type(), i.cause(), i.shipmentId(), i.shipmentCode(), i.packages().stream()
                        .map(p -> new LoadResponse.IncidentPackage(p.packageId(), p.labelCode(), p.lpn())).toList(),
                        i.photos().stream().map(f -> new LoadResponse.File(f.fileId(), f.fileName(),
                                f.contentType())).toList(), i.recordedAt(), i.recordedByName(),
                        i.enteredByManager(), i.cancelledAt(), i.cancelReason())).toList());
    }

    private static LoadResponse.Vehicle vehicle(Dispatching.VehicleView v) {
        return v == null ? null : new LoadResponse.Vehicle(v.typeId(), v.typeCode(), v.typeName(), v.kind(),
                v.boxLengthMm(), v.boxWidthMm(), v.boxHeightMm(), v.maxPayloadKg());
    }

    private static LoadResponse.DocumentPack pack(Dispatching.DocumentPack p) {
        return p == null ? null : new LoadResponse.DocumentPack(p.printId(), p.printedAt(), p.printedBy(),
                p.printedByName(), p.current(), p.documents().stream()
                .map(d -> new LoadResponse.PackDocument(d.key(), d.kind(), d.refCode())).toList());
    }

    LoadScanPreviewResponse toResponse(LoadScanPreviews.Preview p) {
        return new LoadScanPreviewResponse(p.kind(), p.code(), p.lpn(), p.labelCode(), p.scannedVersion(),
                p.currentVersion(), p.current(), p.orderNumber(), p.packageNo(), p.sku(), p.quantity(),
                p.cartonStatus(), p.shipmentCode(), p.loadCode(), p.inThisContext());
    }

    /**
     * The orders of a load's shipments, each once, by order number then id - as the load list gives them (a cancelled
     * shipment does not carry its order).
     */
    private static List<LoadOrderResponse> ordersOf(List<Dispatching.LoadShipment> shipments) {
        return shipments.stream().filter(s -> !"CANCELLED".equals(s.status()))
                .map(s -> new LoadOrderResponse(s.orderId(), s.orderNumber())).distinct()
                .sorted(Comparator.comparing(LoadOrderResponse::orderNumber,
                                Comparator.nullsLast(Comparator.<String>naturalOrder()))
                        .thenComparing(LoadOrderResponse::orderId))
                .toList();
    }

    ControlledCancelResponse toResponse(Dispatching.ControlledCancelResult r) {
        return new ControlledCancelResponse(toResponse(r.cancelled()),
                r.replacement() == null ? null : toResponse(r.replacement()));
    }

    ManifestResponse toResponse(Dispatching.Manifest m) {
        return new ManifestResponse(m.loadCode(), m.status(), m.warehouseName(), m.warehouseAddress(),
                m.vehiclePlate(), m.driverName(), m.driverPhone(), m.carrierRepresentative(), m.signatureRef(), m.handoverNote(),
                m.dispatchedAt(), m.dispatchedByName(), m.shipments().stream().map(s -> new ManifestResponse.Shipment(
                        s.shipmentCode(), s.orderNumber(), s.recipientName(), s.recipientPhone(), s.deliveryAddress(),
                        s.packageCount(), s.weightKg(),
                        s.packages().stream().map(p -> new ManifestResponse.Parcel(p.labelCode(), p.weightKg(),
                                p.lengthCm(), p.widthCm(), p.heightCm(), p.loaded(), p.labelBarcode(), p.lpn(),
                                p.sku(), p.units()))
                                .toList())).toList(),
                m.shipmentCount(), m.packageCount(), m.totalWeightKg(), m.printedAt(), m.loadPlanCode(),
                m.vehicleSeq(), m.vehicleTypeCode(), m.waybillNo());
    }

    ShipmentRowResponse toResponse(Shipments.ShipmentRow r) {
        return new ShipmentRowResponse(r.shipmentId(), r.code(), r.orderId(), r.orderNumber(), r.taskId(),
                r.warehouseId(), r.status(), r.packageCount(),
                r.loadId(), r.loadCode(), r.partial(), r.readyAt(), r.handedOverAt(), r.outcomeAt(),
                r.failureReason(), r.wholeOrderHandover(), r.version(), r.loadPlanId(), r.loadPlanCode(),
                r.deliveryBatchId());
    }

    ShipmentResponse toResponse(Shipments.ShipmentDetail d) {
        return new ShipmentResponse(toResponse(d.shipment()), d.partialNote(), d.failureNote(), d.cancelledAt(),
                d.packages().stream().map(p -> new ShipmentResponse.Parcel(p.packageId(), p.labelCode(), p.status(),
                        p.weightKg(), p.lengthCm(), p.widthCm(), p.heightCm()))
                        .toList(),
                d.timeline().stream().map(s -> new ShipmentResponse.Step(s.status(), s.occurredAt(), s.recordedBy(),
                        s.recordedByName(), s.note(), s.source())).toList(),
                d.reasonCorrections().stream().map(c -> new ShipmentResponse.ReasonCorrection(c.fromReason(),
                        c.fromNote(), c.toReason(), c.toNote(), c.reason(), c.correctedBy(), c.correctedByName(),
                        c.correctedAt())).toList(), d.undoneDeliveredAt(),
                deliveryRecord(deliveries.view(d.shipment().shipmentId())),
                corrections(evidence.corrections(d.shipment().shipmentId())));
    }

    /** Newest first (contract P6). */
    private static List<ShipmentResponse.Correction> corrections(
            List<com.stockflow.fulfillment.internal.service.DeliveryOutcomeEvidence.CorrectionRecord> made) {
        List<ShipmentResponse.Correction> out = new java.util.ArrayList<>(made.size());
        for (int i = made.size() - 1; i >= 0; i--) {
            var c = made.get(i);
            out.add(new ShipmentResponse.Correction(c.id(), c.fromStatus(), c.toStatus(), c.receivedBefore(),
                    c.receivedAfter(), c.cartonOutcomesChanged(), c.reason(), c.failureReason(), c.correctedAt(),
                    c.correctedByName(), c.files().stream().map(f -> new ShipmentResponse.File(f.id(), f.fileName(),
                            f.contentType())).toList()));
        }
        return out;
    }

    private static ShipmentResponse.DeliveryRecord deliveryRecord(
            com.stockflow.fulfillment.internal.service.DeliveryRecords.RecordView r) {
        if (r == null) {
            return null;
        }
        return new ShipmentResponse.DeliveryRecord(r.result(), r.recordedAt(), r.recordedByName(), r.enteredOnBehalf(),
                r.onBehalfNote(), r.deliveredOn(), r.failureReason(), r.failureNote(), r.reservation(),
                files(r.podFiles()), files(r.evidenceFiles()), r.cartons().stream()
                .map(c -> new ShipmentResponse.Carton(c.packageId(), c.labelCode(), c.lpn(), c.sku(), c.productName(),
                        c.outcome(), c.refusalReason(), c.note(), files(c.photos()))).toList(),
                r.receivedCartons(), r.refusedCartons(), r.missingCartons(), r.current() == null ? null
                        : new ShipmentResponse.Current(r.current().status(), r.current().cartons().stream()
                        .map(c -> new ShipmentResponse.Carton(c.packageId(), c.labelCode(), c.lpn(), c.sku(),
                                c.productName(), c.outcome(), c.refusalReason(), c.note(), files(c.photos())))
                        .toList(), r.current().receivedCartons(), r.current().refusedCartons(),
                        r.current().missingCartons()));
    }

    private static List<ShipmentResponse.File> files(
            List<com.stockflow.fulfillment.internal.service.DeliveryRecords.FileView> files) {
        return files.stream().map(f -> new ShipmentResponse.File(f.fileId(), f.fileName(), f.contentType())).toList();
    }
}
