package com.stockflow.order.internal.controller;

import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.controller.dto.LinePrintResponse;
import com.stockflow.order.internal.controller.dto.OrderResponse;
import com.stockflow.order.internal.service.OrderSources;

import java.util.List;

/**
 * Maps the order module's summary types to the web DTOs, and a cancellation fee request in.
 *
 * <p>Hand-written rather than MapStruct, unlike inventory's web mapper: the shapes do not line up. {@code Money} has
 * to be split into an amount and a currency on the way out, which reads better as code than as a MapStruct expression
 * string. Nothing maps an order in: no order is placed over HTTP since team plan 5-2 (kltn-docs 14 BR-01, BR-02).</p>
 */
final class OrderWebMapper {

    private OrderWebMapper() {}

    /** F-1 as the detail shows it; null when there is nothing to show (nothing delivered yet, nor ending). */
    static OrderResponse.SettlementReadiness toSettlement(
            com.stockflow.order.internal.service.SettlementReadiness.View view) {
        return view == null ? null : new OrderResponse.SettlementReadiness(view.branch().name(),
                view.returnWindowDays(), view.returnWindowEndsAt(), view.owing(), view.openReturn(),
                view.uninvoicedShipmentIds(), view.shippingFeeUninvoiced(), view.refundOutstanding(),
                view.completionHeld(), view.returnAdjustmentUnissued(), view.completesAt(), view.closesAt(),
                view.blockers().stream().map(Enum::name).toList(), view.completionHoldable(),
                view.deliveryReductionUnissued(), view.failedDeliveryUnreducedShipmentIds());
    }

    static OrderResponse toResponse(OrderSummary summary) {
        return toResponse(summary, true);
    }

    /** What a back-office reader of an order sees of its customer: the name and code, from one batch lookup. */
    static OrderResponse toResponse(OrderSummary summary, com.stockflow.customer.api.CustomerLabel label) {
        return toResponse(summary, true, label);
    }

    /** The label of an order's customer in a batch read; null when there is none (or the order has no customer). */
    static com.stockflow.customer.api.CustomerLabel labelOf(
            java.util.Map<java.util.UUID, com.stockflow.customer.api.CustomerLabel> labels, java.util.UUID customerId) {
        return labels == null || customerId == null ? null : labels.get(customerId);
    }

    /**
     * {@code internal} false for a customer reading their own order: the agreed cancellation amount and why they pay
     * it are theirs to see, but {@code feeDetail} - what Sales agreed with whom and how it was counted - is the back
     * office's note (review of #109, nit).
     */
    static OrderResponse toResponse(OrderSummary summary, boolean internal) {
        return toResponse(summary, internal, null);
    }

    static OrderResponse toResponse(OrderSummary summary, boolean internal,
                                    com.stockflow.customer.api.CustomerLabel label) {
        return toResponse(summary, internal, label, OrderSources.Extras.NONE);
    }

    /** With where the order came from: its quote and the design of each line's SKU (R5-3, R5-7). */
    static OrderResponse toResponse(OrderSummary summary, boolean internal,
                                    com.stockflow.customer.api.CustomerLabel label, OrderSources.Extras extras) {
        OrderSummary.Lifecycle lifecycle = summary.lifecycle();
        java.util.Map<java.util.UUID, OrderSummary.LineProgress> progress = lifecycle == null ? java.util.Map.of()
                : lifecycle.lines().stream().collect(java.util.stream.Collectors.toMap(OrderSummary.LineProgress::lineId,
                        line -> line));
        return new OrderResponse(
                summary.orderId(),
                summary.orderNumber(),
                summary.customerId(),
                label == null ? null : label.name(),
                label == null ? null : label.code(),
                summary.status().name(),
                summary.total().amount(),
                summary.total().currency().getCurrencyCode(),
                summary.lines().stream()
                        .map(
                                line ->
                                        new OrderResponse.Line(
                                                line.lineId(),
                                                line.sku(),
                                                line.quantity(),
                                                line.unitPrice().amount(),
                                                line.lineTotal().amount(),
                                                line.reservationIds(),
                                                // L5 / L9: a line of a customer's own SKU is printed to the SKU's
                                                // approved snapshot; the line's own is set on a legacy print line only.
                                                line.designSnapshotId() != null ? line.designSnapshotId()
                                                        : extras.design(line.sku()) == null ? null
                                                        : extras.design(line.sku()).designSnapshotId(),
                                                line.designChecksum(),
                                                progress.containsKey(line.lineId())
                                                        ? progress.get(line.lineId()).shippedQuantity() : null,
                                                progress.containsKey(line.lineId())
                                                        ? progress.get(line.lineId()).deliveredQuantity() : null,
                                                progress.containsKey(line.lineId())
                                                        ? progress.get(line.lineId()).cancelledQuantity() : null,
                                                line.requestedDeliveryDate(), line.cartons(), line.unitsPerCarton(),
                                                line.taxRate(),
                                                line.taxAmount() == null ? null : line.taxAmount().amount(),
                                                extras.design(line.sku()) == null ? null
                                                        : extras.design(line.sku()).name(),
                                                extras.design(line.sku()) == null ? null
                                                        : extras.design(line.sku()).previewUrl(),
                                                LinePrintResponse.of(extras.design(line.sku()),
                                                        LinePrintResponse.unitsOf(line.cartons(),
                                                                line.unitsPerCarton(), line.quantity()))))
                        .toList(),
                summary.placedAt(), summary.createdBy(), summary.lastModifiedAt(), summary.lastModifiedBy(),
                summary.contactName(), summary.contactEmail(), summary.contactPhone(),
                toResponse(summary.shippingAddress()), toResponse(summary.billingAddress()),
                summary.warehouseId(), summary.releasedAt(),
                cancellationOf(summary.cancellation(), internal),
                // A customer never reads why the shop holds the order (FRAUD...) nor where it goes back: only the
                // public wording, as on GET /orders/me/{id} (review of G3-2).
                lifecycle == null || !internal || lifecycle.holdReason() == null ? null : lifecycle.holdReason().name(),
                lifecycle == null || !internal || lifecycle.statusBeforeHold() == null ? null
                        : lifecycle.statusBeforeHold().name(),
                lifecycle == null || lifecycle.holdReason() == null ? null
                        : lifecycle.holdReason() == com.stockflow.order.api.HoldReason.CREDIT
                        ? "AWAITING_CREDIT_APPROVAL"
                        // Redelivery spec §5.5: the customer is asked to answer, so the hold says what it waits for.
                        : lifecycle.holdReason() == com.stockflow.order.api.HoldReason.DELIVERY_FAILED
                        ? "AWAITING_DELIVERY_DECISION" : "UNDER_REVIEW",
                lifecycle == null || !internal ? null : lifecycle.holdNote(),
                lifecycle == null ? null : lifecycle.packedAt(),
                lifecycle == null ? null : lifecycle.firstLabeledAt(),
                lifecycle == null ? null : lifecycle.shippedAt(),
                lifecycle == null ? null : lifecycle.deliveredAt(),
                lifecycle == null || lifecycle.deliveryFailureReason() == null ? null
                        : lifecycle.deliveryFailureReason().name(),
                lifecycle == null ? null : lifecycle.completedAt(),
                lifecycle == null ? null : lifecycle.closedAt(),
                lifecycle == null ? null : lifecycle.effectiveTotal(),
                lifecycle == null ? null : lifecycle.amountDueBeforeHandover(),
                lifecycle == null ? List.of() : lifecycle.shipments().stream()
                        .map(shipment -> new OrderResponse.Shipment(shipment.shipmentId(), shipment.status().name(),
                                shipment.amount(), shipment.handedOverAt(),
                                shipment.outcomeAt(),
                                shipment.failureReason() == null ? null : shipment.failureReason().name(),
                                shipment.lines().stream()
                                        .map(line -> new OrderResponse.ShipmentLine(line.lineId(), line.quantity()))
                                        .toList(),
                                // Order.closeLostShipment refuses a cancelled or closed order too.
                                shipment.lostClosable() && summary.status() != com.stockflow.order.api.OrderStatus.CANCELLED
                                        && summary.status() != com.stockflow.order.api.OrderStatus.CLOSED,
                                shipment.deliveryBatchId()))
                        .toList(),
                lifecycle == null ? null : lifecycle.allowPartialShipment(),
                // Printing is outside the system: whatever an order holds is in stock, so the goods are ready.
                lifecycle == null ? null : Boolean.TRUE,
                summary.charges() == null ? null : summary.charges().netTotal().amount(),
                summary.charges() == null ? null : summary.charges().taxTotal().amount(),
                summary.charges() == null || summary.charges().fees() == null ? null : summary.charges().fees().stream()
                        .map(fee -> new OrderResponse.Fee(fee.kind().name(), fee.sku(), fee.amount().amount(),
                                fee.taxRate(), fee.taxAmount().amount(), fee.cartonSurchargePerCarton(),
                                fee.cartonSurchargeReason(), fee.cartons())).toList(),
                extras.sourceQuoteId(), extras.sourceQuoteNumber()).withLoadingStarted(loadingStarted(summary))
                .withVersion(internal ? summary.version() : null);
    }

    /** The release readiness as the order answers it (L2 / L7); null for none. */
    static OrderResponse.ReleaseReadiness toReadiness(
            com.stockflow.order.internal.service.OrderReleases.ReleaseReadiness readiness) {
        return readiness == null ? null : new OrderResponse.ReleaseReadiness(readiness.releasable(), readiness.reason(),
                readiness.kind(), readiness.deliveryBatchId(), readiness.batchSeq(), readiness.neededCartons(),
                readiness.heldCartons());
    }

    /**
     * LC-HUY / LC-SAUXEP: whether the first vehicle carrying the order has been handed over (04/12/2026; before, a carton
     * scanned onto a truck) - the clients hide Cancel and the
     * address change then. True from that moment (the order's own fact), and for an order past it that has no such
     * fact: goods left on a vehicle, a shipment handed over, or an order partly or wholly shipped (PARTIALLY_FULFILLED,
     * SHIPPED and what follows), also when it is held from there. Never null.
     */
    static boolean loadingStarted(OrderSummary summary) {
        OrderSummary.Lifecycle life = summary.lifecycle();
        if (life == null) {
            return false;
        }
        if (life.packedForGood() || life.goodsLeftAt() != null || life.shippedAt() != null
                || life.shipments().stream().anyMatch(s -> s.handedOverAt() != null)) {
            return true;
        }
        com.stockflow.order.api.OrderStatus standing = summary.status() == com.stockflow.order.api.OrderStatus.ON_HOLD
                && life.statusBeforeHold() != null ? life.statusBeforeHold() : summary.status();
        return switch (standing) {
            case PARTIALLY_FULFILLED, SHIPPED, DELIVERY_FAILED, DELIVERED, RETURN_REQUESTED, RETURNED, REFUNDED,
                 PARTIALLY_REFUNDED, COMPLETED -> true;
            default -> false;
        };
    }

    /**
     * The responses naming their warehouse, from {@code warehouses} (one batch lookup for the answer); a response
     * without a warehouse, or whose warehouse is unknown, keeps nulls.
     */
    static OrderResponse withWarehouse(OrderResponse response,
                                       java.util.Map<java.util.UUID, com.stockflow.warehouse.api.WarehouseView> warehouses) {
        var site = response.warehouseId() == null ? null : warehouses.get(response.warehouseId());
        return site == null ? response : response.withWarehouse(site.prefix(), site.name());
    }

    /**
     * The response with its order's payment figures from {@code amounts} (one batch read for the page, audit bo-17); an
     * order that is not a key - no installments yet, or a caller who does not read them - keeps nulls.
     */
    /**
     * The cancellation as the order answers it. A fee the company bears (D50) charged the customer nothing, so a
     * customer's view carries no fee at all - no amount, no reason, no bearer - and staff read the amount with its
     * bearer.
     */
    private static OrderResponse.Cancellation cancellationOf(OrderSummary.Cancellation c, boolean internal) {
        if (c == null) {
            return null;
        }
        boolean hidden = !internal && c.feeBearer() == com.stockflow.order.api.CancellationFeeBearer.COMPANY;
        return new OrderResponse.Cancellation(c.reasonCode() == null ? null : c.reasonCode().name(), c.reason(),
                c.retainedAmount(), hidden ? null : c.feeReason(), internal ? c.feeDetail() : null,
                hidden ? null : c.feeAmount(), internal && c.feeBearer() != null ? c.feeBearer().name() : null);
    }

    /** The back-office list's badge: whether the company bears a fee of the order (D50). */
    static OrderResponse withFeeBearerBadge(OrderResponse response, java.util.Set<java.util.UUID> bornByCompany) {
        return response.withFeeBorneByCompany(bornByCompany.contains(response.orderId()));
    }

    static OrderResponse withPayment(OrderResponse response,
                                     java.util.Map<java.util.UUID, com.stockflow.payment.api.OrderPaymentAmounts> amounts) {
        var money = amounts.get(response.orderId());
        return money == null ? response : response.withPayment(money.paid(), money.outstanding(), money.overdue());
    }

    /** An address as the order answers it; null for none. */
    static OrderResponse.Address toAddress(OrderSummary.AddressSummary address) {
        return toResponse(address);
    }

    private static OrderResponse.Address toResponse(OrderSummary.AddressSummary address) {
        if (address == null) return null;
        return new OrderResponse.Address(
                address.recipientName(),
                address.phone(),
                address.line1(),
                address.line2(),
                address.wardCode(),
                address.wardName(),
                address.provinceCode(),
                address.provinceName(),
                address.countryCode(),
                address.postalCode());
    }

    /**
     * The agreed fee of a request with its bearer (D46, D50): Sales choose it on every fee and nothing is preselected,
     * so a fee without {@code feeBearer} is refused (400, a message in Vietnamese), and so is a bearer with no fee.
     *
     * @param percentKept whether the request also keeps a share of the money collected - a bearer may then stand
     *                    without an agreed fee, for the share (the domain refuses both forms together)
     */
    static com.stockflow.order.api.CancellationFee toFee(
            com.stockflow.order.internal.controller.dto.CancellationFeeRequest request,
            com.stockflow.order.api.CancellationFeeBearer feeBearer, boolean percentKept) {
        if (request == null) {
            if (feeBearer != null && !percentKept) {
                throw new com.stockflow.common.error.BusinessException(
                        com.stockflow.common.error.ErrorCode.VALIDATION_FAILED, "feeBearer goes with a fee")
                        .localized("refusal.order.feeBearerWithoutFee");
            }
            return null;
        }
        if (feeBearer == null) {
            throw new com.stockflow.common.error.BusinessException(
                    com.stockflow.common.error.ErrorCode.VALIDATION_FAILED, "feeBearer is required with a fee")
                    .localized("refusal.order.feeBearerRequired");
        }
        return new com.stockflow.order.api.CancellationFee(request.amount(), request.reason(), request.detail(),
                feeBearer);
    }

    /** Whether a share of the money collected is kept: a percentage above zero. */
    static boolean keepsShare(java.math.BigDecimal retainedPercent) {
        return retainedPercent != null && retainedPercent.signum() > 0;
    }
}
