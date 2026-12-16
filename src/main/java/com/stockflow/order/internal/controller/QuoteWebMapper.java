package com.stockflow.order.internal.controller;

import com.stockflow.order.internal.controller.dto.LinePrintResponse;
import com.stockflow.order.internal.controller.dto.QuoteRequests;
import com.stockflow.order.internal.controller.dto.QuoteResponse;
import com.stockflow.order.internal.controller.dto.QuoteRowResponse;
import com.stockflow.order.internal.controller.dto.QuoteStatusCountsResponse;
import com.stockflow.order.internal.service.Quotes;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Between the quote DTOs and the application records; no rule lives here. */
final class QuoteWebMapper {

    private QuoteWebMapper() {
    }

    static List<Quotes.Line> lines(List<QuoteRequests.Line> lines) {
        return lines.stream().map(line -> new Quotes.Line(line.sku(), line.cartons(), line.tiers() == null ? null
                        : line.tiers().stream().map(t -> new Quotes.Tier(t.minQuantity(), t.unitPrice())).toList(),
                        false, line.batchCartons(), line.shippingSurchargePerCarton(), line.cartonPrice(),
                        line.amendsOrderLineId(), line.cartonSurchargePerCarton(), line.cartonSurchargeReason()))
                .toList();
    }

    /** F3: the price of one carton from the price of a piece; null when either is unknown. */
    static java.math.BigDecimal perCarton(java.math.BigDecimal unitPrice, Integer unitsPerCarton) {
        return unitPrice == null || unitsPerCarton == null ? null
                : unitPrice.multiply(java.math.BigDecimal.valueOf(unitsPerCarton));
    }

    static List<Quotes.Fee> fees(List<QuoteRequests.Fee> fees) {
        return fees == null ? List.of() : fees.stream()
                .map(fee -> new Quotes.Fee(fee.kind(), fee.sku(), fee.amount(), fee.taxRate())).toList();
    }

    private static QuoteResponse.Totals totals(Quotes.Totals totals) {
        return totals == null ? null
                : new QuoteResponse.Totals(totals.subtotal(), totals.fees(), totals.tax(), totals.total());
    }

    static QuoteResponse toResponse(Quotes.QuoteView q) {
        return new QuoteResponse(q.id(), q.quoteNumber(), q.customerId(), q.status().name(), q.revision(),
                q.validUntil(), q.terms(), q.requestedDeliveryDate(),
                q.legacy(),
                q.lines().stream().map(l -> new QuoteResponse.Line(l.id(), l.lineNo(), l.measure(), l.sku(), l.cartons(),
                        l.unitsPerCarton(), l.units(), l.designSnapshotId(), l.printSpec(), l.priced(), l.moq(),
                        l.tiers().stream().map(t -> new QuoteResponse.Tier(t.minQuantity(), t.unitPrice())).toList(),
                        l.proposedUnitPrice(), l.proposedLineTotal(), l.acceptedCartons(), l.acceptedUnits(),
                        l.acceptedUnitPrice(), l.acceptedLineTotal(), l.taxClass(), l.taxRate(), l.proposedTax(),
                        l.acceptedTax(), l.purchasability() == null ? null : l.purchasability().name(),
                        l.designName(), l.previewUrl(), l.productName(), l.variantName(), l.batchCartons(),
                        l.shippingSurchargePerCarton(), perCarton(l.proposedUnitPrice(), l.unitsPerCarton()),
                        perCarton(l.acceptedUnitPrice(), l.unitsPerCarton()), l.cartonSurchargePerCarton(),
                        l.cartonSurchargeReason(), LinePrintResponse.of(l.print(),
                                LinePrintResponse.unitsOf(l.cartons(), l.unitsPerCarton(), l.units())))).toList(),
                q.fees().stream().map(f -> new QuoteResponse.Fee(f.id(), f.kind().name(), f.sku(), f.amount(),
                        f.taxClass(), f.taxRate(), f.tax(), f.reason(), f.cartonSurchargePerCarton(), f.cartons()))
                        .toList(),
                q.priced(), totals(q.proposed()), totals(q.accepted()), q.proposedTotal(), q.acceptedTotal(), q.sentAt(), q.sentBy(), q.respondedAt(), q.respondedBy(), q.customerFeedback(),
                q.cancellationReason(),
                q.convertedOrder() == null ? null : new QuoteResponse.Order(q.convertedOrder().orderId(),
                        q.convertedOrder().orderNumber(), q.convertedOrder().status().name(), q.convertedOrder().total()),
                q.convertedAt(),
                q.history().stream().map(t -> new QuoteResponse.Transition(t.revision(),
                        t.fromStatus() == null ? null : t.fromStatus().name(), t.toStatus().name(), t.reason(),
                        t.changedAt(), t.changedBy(), t.changedByName())).toList(),
                q.createdAt(), q.createdBy(), q.version(), q.customerName(), q.customerCode(), q.sentByName(),
                q.respondedByName(), q.priceReviewPending(),
                q.priceReview() == null ? null : new QuoteResponse.PriceReview(q.priceReview().id(),
                        q.priceReview().revision(), q.priceReview().outcome(), q.priceReview().submittedAt(),
                        q.priceReview().submittedBy(), q.priceReview().submittedByName(), q.priceReview().dueAt(),
                        q.priceReview().decidedAt(), q.priceReview().decidedBy(), q.priceReview().decidedByName(),
                        q.priceReview().reason(), checkLines(q.priceReview().lines())),
                q.priceCheck() == null ? null : new QuoteResponse.PriceCheck(q.priceCheck().needsApproval(),
                        q.priceCheck().ready(), q.priceCheck().snapshot(), checkLines(q.priceCheck().lines()),
                        q.priceCheck().plateFees().stream().map(p -> new QuoteResponse.PlateFeeCheck(p.sku(),
                                p.decision(), p.reason(), p.floorAmount(), p.prefillAmount(), p.amount(), p.verdict(),
                                p.needsApproval(), p.cause(), p.plateStatus(), p.keepUntil())).toList()),
                q.plannedDeliveryBatches(), q.deliveryProvinceCode(), q.deliveryProvinceName(), q.deliveryAddressId(),
                address(q.deliveryAddress()), q.originWarehouseId(), q.originWarehouseName(), q.shippingFeeDerived(),
                freight(q.freight()), q.projectId(), q.projectName(), q.noProject(), q.revising(), q.revisionCause(),
                q.revisionNote(), q.pendingMergeAsks(), q.supplement(), shippingFeeDetail(q.shippingFeeDetail()),
                q.pendingMergeAskCount(), q.baseQuotePendingMergeAsks(), q.requotedFrom());
    }

    private static QuoteResponse.ShippingFeeDetail shippingFeeDetail(Quotes.ShippingFeeDetail d) {
        return d == null ? null : new QuoteResponse.ShippingFeeDetail(d.revision(), d.sent(),
                d.policyId(), d.policyVersionNo(), d.status(), d.km(), d.bandCode(), d.bandChosenByHand(),
                d.batches().stream().map(b -> new QuoteResponse.ShippingFeeBatch(b.batchNo(), b.volumeM3(),
                        b.dropFee(), b.volumeFee(), b.extraKmFee(), b.subtotal(), b.minimumApplied(), b.fee(),
                        b.chargedFee())).toList(), d.distanceFee(), d.shippingFee(), d.computedAt(),
                d.unmeasuredSkus(), d.roundingDifference());
    }

    private static QuoteResponse.DeliveryAddress address(Quotes.DeliveryAddressView a) {
        return a == null ? null : new QuoteResponse.DeliveryAddress(a.recipientName(), a.phone(), a.line1(), a.line2(),
                a.wardCode(), a.wardName(), a.provinceCode(), a.provinceName(), a.countryCode(), a.postalCode(),
                a.latitude(), a.longitude(), a.geoSource());
    }

    private static QuoteResponse.Freight freight(Quotes.FreightView f) {
        return f == null ? null : new QuoteResponse.Freight(f.estimateId(), f.matchesOffer(), f.suggestedFee(), f.fee(),
                f.computedAt(), f.computedByName());
    }

    private static List<QuoteResponse.PriceCheckLine> checkLines(List<Quotes.PriceCheckLine> lines) {
        return lines.stream().map(line -> new QuoteResponse.PriceCheckLine(line.lineNo(), line.sku(), line.cartons(),
                line.needsApproval(), line.tiers().stream().map(tier -> new QuoteResponse.PriceCheckTier(
                        tier.minQuantity(), tier.unitPrice(), tier.floorUnitPrice(), tier.suggestedUnitPrice(),
                        tier.costValidUntil(), tier.verdict(), tier.needsApproval())).toList())).toList();
    }

    static QuoteRowResponse toResponse(Quotes.Row r) {
        return new QuoteRowResponse(r.id(), r.quoteNumber(), r.customerId(), r.status().name(), r.revision(),
                r.validUntil(), r.sentAt(), r.convertedOrderId(), r.createdAt(), r.version(), r.total(),
                r.lineCount(), r.firstItemName(), r.customerName(), r.customerCode(), r.convertedOrderNumber(),
                r.priceReviewPending(), r.convertedOrderStatus() == null ? null : r.convertedOrderStatus().name(),
                r.projectId(), r.projectName(), r.noProject(), r.kind(), r.baseQuoteId(), r.pendingMergeAskCount());
    }

    static QuoteStatusCountsResponse toResponse(Quotes.StatusCounts counts) {
        Map<String, Long> byStatus = new LinkedHashMap<>();
        counts.byStatus().forEach((status, count) -> byStatus.put(status.name(), count));
        return new QuoteStatusCountsResponse(byStatus, counts.total(), counts.priceReviewPending());
    }
}
