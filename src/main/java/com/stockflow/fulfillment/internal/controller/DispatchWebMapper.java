package com.stockflow.fulfillment.internal.controller;

import com.stockflow.fulfillment.internal.controller.dto.CarrierConnectionRequest;
import com.stockflow.fulfillment.internal.controller.dto.CarrierResponse;
import com.stockflow.fulfillment.internal.controller.dto.CarrierServiceCodeResponse;
import com.stockflow.fulfillment.internal.controller.dto.ControlledCancelResponse;
import com.stockflow.fulfillment.internal.controller.dto.FreightBudgetResponse;
import com.stockflow.fulfillment.internal.controller.dto.FreightOverrunReviewResponse;
import com.stockflow.fulfillment.internal.service.FreightOverrunReviews;
import com.stockflow.fulfillment.internal.controller.dto.LoadResponse;
import com.stockflow.fulfillment.internal.controller.dto.LoadRowResponse;
import com.stockflow.fulfillment.internal.controller.dto.ManifestResponse;
import com.stockflow.fulfillment.internal.controller.dto.ShipmentResponse;
import com.stockflow.fulfillment.internal.controller.dto.ShipmentRowResponse;
import com.stockflow.common.i18n.Messages;
import com.stockflow.fulfillment.internal.service.CarrierRefusals;
import com.stockflow.fulfillment.internal.service.CarrierServiceCodes;
import com.stockflow.fulfillment.internal.service.Carriers;
import com.stockflow.fulfillment.internal.service.Dispatching;
import com.stockflow.fulfillment.internal.service.Shipments;
import org.springframework.stereotype.Component;

/** Carriers, loads, manifests and shipments to their wire format (G4-2a). */
@Component
class DispatchWebMapper {

    /** The status of a booking the carrier refused ({@code CarrierBookingJpaEntity.FAILED}, as the view carries it). */
    private static final String BOOKING_FAILED = "FAILED";

    private final Messages messages;

    DispatchWebMapper(Messages messages) {
        this.messages = messages;
    }

    CarrierResponse toResponse(Carriers.CarrierView c) {
        Carriers.ConnectionView k = c.connection();
        return new CarrierResponse(c.id(), c.code(), c.name(), c.contactName(), c.contactPhone(), c.status(),
                new CarrierResponse.Connection(k.type(), k.webhookEnabled(), k.webhookSecretConfigured(),
                        k.webhookAuthHeader(), k.webhookAuthValueConfigured(), k.webhookAuthValueNextConfigured(),
                        k.apiEnvironment(), k.apiAccount(), k.apiKeyConfigured(), k.failureReasonMap()), c.version());
    }

    CarrierServiceCodeResponse toResponse(CarrierServiceCodes.ServiceCode c) {
        return new CarrierServiceCodeResponse(c.vehicleTypeId(), c.vehicleTypeCode(), c.provinceCode(),
                c.carrierCityCode(), c.serviceCode());
    }

    Carriers.ConnectionInput toInput(CarrierConnectionRequest r) {
        return r == null ? null : new Carriers.ConnectionInput(r.connectionType(), r.webhookEnabled(),
                r.webhookSecret(), r.webhookAuthHeader(), r.webhookAuthValue(), r.apiEnvironment(), r.apiAccount(),
                r.apiKey(), r.failureReasonMap());
    }

    LoadRowResponse toResponse(Dispatching.LoadRow r) {
        return new LoadRowResponse(r.loadId(), r.code(), r.warehouseId(), r.status(), r.carrierId(),
                r.carrierName(), r.vehiclePlate(), r.driverName(), r.shipmentCount(), r.packageCount(),
                r.loadingStartedAt(), r.dispatchedAt(), r.version(), r.loadPlanId(), r.loadPlanCode(), r.vehicleSeq(),
                r.waybillNo(), r.warehouseCode(), r.warehouseName());
    }

    LoadResponse toResponse(Dispatching.LoadDetail d) {
        Dispatching.BookedPriceView price = d.bookedPrice();
        return new LoadResponse(d.loadId(), d.code(), d.warehouseId(), d.warehouseName(), d.status(), d.carrierId(),
                d.carrierCode(), d.carrierName(), d.vehiclePlate(), d.driverName(), d.driverPhone(),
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
                d.waybillNo(), d.carrierConnectionType(), d.carrierBooking() == null ? null
                        : new LoadResponse.CarrierBooking(d.carrierBooking().status(), d.carrierBooking().carrierOrderId(),
                        d.carrierBooking().trackingLink(), d.carrierBooking().requestedAt(),
                        d.carrierBooking().bookedAt(), refusalAsAdvice(d.carrierBooking().status(),
                        d.carrierBooking().lastError())),
                d.handoverWarnings().stream().map(w -> new LoadResponse.HandoverWarning(w.orderId(), w.orderNumber(),
                        w.reasonCode(), w.reasonCodes(), w.amountDue(), w.currency(), w.deliveryBatchSeq(),
                        w.windowStart())).toList(), d.loadingStartedByName(), d.bookedByName(), d.warehouseCode(),
                d.driverReleasedAt(), price == null ? null : price.price(), price == null ? null : price.vat(),
                price == null ? null : price.source(), price == null ? null : price.at(),
                price == null ? null : price.freightBudget(),
                price == null ? null : price.budgetStatus(), price == null ? null : price.thresholdPercent(),
                price == null ? null : price.overrunReviewId(), price == null ? null : freightCheck(price.budgetStatus()));
    }

    /**
     * Whether the trip's price was checked against its budget (review fix 2026-12-01): CHECKED (FULL), or skipped -
     * SKIPPED_NO_BUDGET (NONE: orders of before the change) or SKIPPED_INCOMPLETE_BUDGET (PARTIAL: some cartons have no
     * budget, so the budget would undercount the goods). Null for a status that is null.
     */
    static String freightCheck(String budgetStatus) {
        if (budgetStatus == null) {
            return null;
        }
        return switch (budgetStatus) {
            case "FULL" -> "CHECKED";
            case "PARTIAL" -> "SKIPPED_INCOMPLETE_BUDGET";
            default -> "SKIPPED_NO_BUDGET";
        };
    }

    /** F5's {@code FreightOverrunReviewResponse}; null in, null out. */
    FreightOverrunReviewResponse toResponse(FreightOverrunReviews.ReviewView r) {
        return r == null ? null : new FreightOverrunReviewResponse(r.id(), r.status(), r.loadId(), r.loadCode(),
                r.loadStatus(), r.warehouseId(), r.warehouseName(), r.carrierId(), r.carrierName(), r.vehicleTypeCode(),
                r.vehicleTypeName(), r.priceExclVat(), r.priceSource(), r.serviceCode(), r.pickupAt(),
                r.freightBudget(), r.budgetStatus(), r.thresholdPercent(), r.overrunPercent(), r.approvalLimit(),
                r.orders().stream().map(o -> new FreightOverrunReviewResponse.Order(o.orderId(), o.orderNumber(),
                        o.customerName())).toList(), r.requestNote(), r.requestedAt(), r.requestedBy(),
                r.requestedByName(), r.decidedAt(), r.decidedBy(), r.decidedByName(), r.decisionNote(), r.usable(),
                r.version());
    }

    /** F3's {@code FreightBudgetResponse}. */
    FreightBudgetResponse toResponse(FreightOverrunReviews.BudgetView b) {
        return new FreightBudgetResponse(b.loadId(), b.loadCode(), b.freightBudget(), b.budgetStatus(),
                b.thresholdPercent(), b.approvalLimit(), b.cartons(), b.cartonsWithoutBudget(),
                b.orders().stream().map(o -> new FreightBudgetResponse.Order(o.orderId(), o.orderNumber(),
                        o.customerName(), o.cartons(), o.budget())).toList(), toResponse(b.pendingReview()),
                b.approvedReviews().stream().map(this::toResponse).toList(), toResponse(b.lastRejected()),
                freightCheck(b.budgetStatus()));
    }

    ControlledCancelResponse toResponse(Dispatching.ControlledCancelResult r) {
        return new ControlledCancelResponse(toResponse(r.cancelled()),
                r.replacement() == null ? null : toResponse(r.replacement()));
    }

    ManifestResponse toResponse(Dispatching.Manifest m) {
        return new ManifestResponse(m.loadCode(), m.status(), m.warehouseName(), m.warehouseAddress(),
                m.carrierCode(), m.carrierName(), m.carrierContactName(), m.carrierContactPhone(), m.vehiclePlate(),
                m.driverName(), m.driverPhone(), m.carrierRepresentative(), m.signatureRef(), m.handoverNote(),
                m.dispatchedAt(), m.dispatchedByName(), m.shipments().stream().map(s -> new ManifestResponse.Shipment(
                        s.shipmentCode(), s.orderNumber(), s.recipientName(), s.recipientPhone(), s.deliveryAddress(),
                        s.packageCount(), s.weightKg(),
                        s.packages().stream().map(p -> new ManifestResponse.Parcel(p.labelCode(), p.weightKg(),
                                p.lengthCm(), p.widthCm(), p.heightCm(), p.loaded()))
                                .toList())).toList(),
                m.shipmentCount(), m.packageCount(), m.totalWeightKg(), m.printedAt(), m.loadPlanCode(),
                m.vehicleSeq(), m.vehicleTypeCode(), m.waybillNo());
    }

    ShipmentRowResponse toResponse(Shipments.ShipmentRow r) {
        return new ShipmentRowResponse(r.shipmentId(), r.code(), r.orderId(), r.orderNumber(), r.taskId(),
                r.warehouseId(), r.status(), r.packageCount(), r.carrierId(), r.carrierName(),
                r.loadId(), r.loadCode(), r.partial(), r.readyAt(), r.handedOverAt(), r.outcomeAt(),
                r.failureReason(), r.wholeOrderHandover(), r.version());
    }

    ShipmentResponse toResponse(Shipments.ShipmentDetail d) {
        return new ShipmentResponse(toResponse(d.shipment()), d.partialNote(), d.failureNote(), d.cancelledAt(),
                d.packages().stream().map(p -> new ShipmentResponse.Parcel(p.packageId(), p.labelCode(), p.status(),
                        p.weightKg(), p.lengthCm(), p.widthCm(), p.heightCm()))
                        .toList(),
                d.timeline().stream().map(s -> new ShipmentResponse.Step(s.status(), s.occurredAt(), s.recordedBy(),
                        s.recordedByName(), s.note(), s.source(), s.carrierEventId())).toList(),
                d.reasonCorrections().stream().map(c -> new ShipmentResponse.ReasonCorrection(c.fromReason(),
                        c.fromNote(), c.toReason(), c.toNote(), c.reason(), c.correctedBy(), c.correctedByName(),
                        c.correctedAt())).toList(), d.undoneDeliveredAt());
    }

    /**
     * The booking's last error as a dispatcher reads it: the refusal of a FAILED booking whose code the bundles know is
     * answered as what to do and who does it; anything else - another status's error, an unknown code - as it was
     * stored (the carrier's words, or the server's own English).
     */
    String refusalAsAdvice(String status, String lastError) {
        if (!BOOKING_FAILED.equals(status)) {
            return lastError;
        }
        String key = CarrierRefusals.keyOf(CarrierRefusals.codeOf(lastError));
        return key == null ? lastError : messages.get(key, lastError);
    }
}
