package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One of the signed-in customer's orders: status, timeline, what is printed and where delivery stands
 * (SCRUM-245/264).
 *
 * <p>Deliberately not {@link OrderResponse}: it leaves out everything internal to the shop - stock
 * reservations, design checksums, who created or changed the order, the warehouse, the contact block
 * and the free-text cancellation reason.</p>
 */
@Schema(name = "CustomerOrderDetail")
public record CustomerOrderDetailResponse(
        UUID orderId,

        @Schema(example = "SO-20260907-000431")
        String orderNumber,

        @Schema(example = "ON_HOLD")
        String status,

        @Schema(example = "UNDER_REVIEW", description = "What the customer reads: AWAITING_CONTRACT, CONTRACT_UPDATING (the order is a DRAFT again "
                + "while the contract it was sent is redrawn - audit C1), AWAITING_PAYMENT, "
                + "UNDER_REVIEW, CONFIRMED, AWAITING_STOCK, IN_PRODUCTION (legacy), PREPARING, SHIPPING, DELIVERED, "
                + "RETURN_REQUESTED (a return is being decided; the goods are still the customer's), CANCELLED, "
                + "RETURNED (the order ended in a return and nothing of it stayed with the customer) or "
                + "PARTIALLY_RETURNED (it ended in a return but the customer kept delivered goods). Parse tolerantly: "
                + "more may come")
        String statusGroup,

        @Schema(example = "AWAITING_CREDIT_APPROVAL", description = "Set only while the order is ON_HOLD: "
                + "AWAITING_CREDIT_APPROVAL, AWAITING_DELIVERY_DECISION (goods of a failed delivery are back; the "
                + "customer is asked to choose - see deliveryFailures) or UNDER_REVIEW. Parse tolerantly")
        String holdReasonPublic,

        BigDecimal total,

        @Schema(example = "VND")
        String currency,

        Instant placedAt,

        OrderResponse.Address shippingAddress,

        List<Line> lines,

        @Schema(description = "Oldest first")
        List<TimelineEntry> timeline,

        @Schema(example = "NOT_SHIPPED", description = "NOT_SHIPPED, IN_TRANSIT, PARTIALLY_DELIVERED, DELIVERY_FAILED, "
                + "DELIVERED, RETURNED or PARTIALLY_RETURNED (ended in a return, the customer kept delivered goods) - only "
                + "what staff have recorded; nothing is tracked after handover to the carrier. Parse tolerantly: more may "
                + "come")
        String deliveryState,

        @Schema(description = "What the customer may do now (G3-2): the portal shows these buttons instead of keeping "
                + "its own list of statuses")
        AllowedActions allowedActions,

        @Schema(description = "The customer's latest cancellation request and its decision; null when they never asked")
        CancellationRequest cancellationRequest,

        @Schema(description = "G4-2a: the shipments handed over to a carrier, oldest first (kltn-docs 09 BR-05); empty "
                + "until the first handover. Every order ships as a full truckload (09 BR-08). Nothing is tracked "
                + "between handover and the outcome staff record")
        List<Shipment> shipments,

        @Schema(description = "4B-3 (14 BR-09): the total before tax - the lines and the fee lines; total is it plus "
                + "taxAmount. An order placed without VAT has its total here and taxAmount 0")
        BigDecimal netAmount,

        @Schema(description = "4B-3 (14 BR-21): the VAT of every line and fee line, each rounded to the dong")
        BigDecimal taxAmount,

        @Schema(description = "4B-3: the plate fee of each SKU produced for the first time, and the shipping fee")
        List<Fee> fees,

        @Schema(description = "R5-7: the quote the order was converted from; null for an order no quote became")
        UUID sourceQuoteId,

        @Schema(example = "QT-20261109-0007", description = "R5-7: that quote's number; set where sourceQuoteId is")
        String sourceQuoteNumber,

        @Schema(description = "HOP-DONG-API-2 AC: when the delivery address last changed after the contract was signed, "
                + "with the customer's consent - the change the contract's appendix states "
                + "(GET /orders/me/{orderId}/contract/appendix); null when it never did")
        Instant shippingAddressChangedAt,

        @Schema(description = "WF-05 redelivery spec §5.5: the order's shipments that came back and what they wait "
                + "for; empty when none did")
        List<DeliveryFailure> deliveryFailures,

        @Schema(description = "Flow audit 2026-12-03 §6.4: the supplementary quotes applied to the order, oldest first "
                + "(supplementNumber, appliedAt, totalBefore, totalAfter, contractRevision); empty when none")
        List<com.stockflow.order.internal.service.OrderSupplementViews.Amendment> amendments,

        @Schema(description = "§6.5: the order's supplementary quote sent to the customer and still open - the contract "
                + "is not signed until it is answered; null when none", nullable = true)
        com.stockflow.order.internal.service.OrderSupplementViews.OpenSupplement openSupplement
) {

    public CustomerOrderDetailResponse {
        amendments = amendments == null ? List.of() : List.copyOf(amendments);
    }

    @Schema(name = "CustomerOrderDeliveryFailure")
    public record DeliveryFailure(
            @Schema(description = "The shipment that came back") UUID shipmentId,
            @Schema(example = "AWAITING_DECISION", description = "AWAITING_DECISION (the customer is asked to choose: "
                    + "deliver again or cancel what was not delivered), REDELIVERY_SCHEDULED, REDELIVERED, CANCELLED (the "
                    + "undelivered rest terminated) or RETURNED (the goods came back and were settled as the carrier's "
                    + "- nothing for the customer to decide). Parse tolerantly: more may come") String state,
            @Schema(description = "When the customer's answer period ends (the start of the day after its last day); "
                    + "null unless AWAITING_DECISION", nullable = true) Instant decisionDueAt,
            @Schema(description = "How the goods are delivered again: OWN_TRIP (a trip of their own) or "
                    + "WITH_NEXT_BATCH (with the next delivery batch); null before Sales decided",
                    allowableValues = {"OWN_TRIP", "WITH_NEXT_BATCH"}, nullable = true) String redeliveryMode,
            @Schema(description = "WITH_NEXT_BATCH: the seq of the batch the goods ride with", nullable = true)
            Integer travelsWithBatchSeq,
            @Schema(description = "The redelivery fee owed, VND before VAT; null while none is (a current case: until "
                    + "the Accountant entered one above 0)",
                    nullable = true) BigDecimal redeliveryFeeNet,
            @Schema(description = "Its VAT", nullable = true) BigDecimal redeliveryFeeTax,
            @Schema(description = "redeliveryFeeNet + redeliveryFeeTax: invoiced on the redelivery shipment's "
                    + "e-invoice and owed as an installment from its handover", nullable = true)
            BigDecimal redeliveryFeeTotal,
            @Schema(description = "The shipment that carried the goods again, once handed over", nullable = true)
            UUID redeliveryShipmentId,
            @Schema(description = "P7a: the code of the shipment that failed", nullable = true) String shipmentCode,
            @Schema(description = "P7a: the seq of its delivery batch", nullable = true) Integer deliveryBatchSeq,
            @Schema(description = "P7a: the direction Sales decided (REDELIVER_SEPARATE, REDELIVER_WITH_NEXT_BATCH, "
                    + "REDELIVER_NEW_ADDRESS, HOLD_FOR_CUSTOMER, TERMINATE); null while undecided", nullable = true)
            String decision,
            @Schema(description = "P7a: the last day the customer may answer", nullable = true)
            java.time.LocalDate replyDueOn) {
    }

    @Schema(name = "CustomerOrderFee")
    public record Fee(
            @Schema(example = "PLATE_FEE", description = "PLATE_FEE, SHIPPING_FEE or CARTON_SURCHARGE (pricing plan "
                    + "2026-12-03 section 4)") String kind,
            @Schema(description = "The SKU a plate fee is for; null on the shipping fee") String sku,
            BigDecimal amount,
            BigDecimal taxRate,
            BigDecimal taxAmount,
            @Schema(description = "CARTON_SURCHARGE only: the surcharge per carton, VND before VAT", nullable = true)
            BigDecimal cartonSurchargePerCarton,
            @Schema(description = "CARTON_SURCHARGE only: why, as the customer reads it", nullable = true)
            String cartonSurchargeReason,
            @Schema(description = "CARTON_SURCHARGE only: the cartons it is charged on (amount = per carton x cartons)",
                    nullable = true) Integer cartons) {

        public Fee(String kind, String sku, BigDecimal amount, BigDecimal taxRate, BigDecimal taxAmount) {
            this(kind, sku, amount, taxRate, taxAmount, null, null, null);
        }
    }

    @Schema(name = "CustomerOrderShipment")
    public record Shipment(
            @Schema(description = "WF-05 TH-1: the id a return of this shipment's goods names (POST /api/v1/returns, "
                    + "shipmentId) - required when the order was delivered in more than one shipment. Null only for "
                    + "an order whose goods left as a whole with no shipment recorded; its return names none")
            UUID shipmentId,
            @Schema(example = "SO-20261021-000123-S1", description = "Null for a shipment recorded before 2026-10-21")
            String shipmentCode,
            @Schema(example = "HANDED_OVER", description = "HANDED_OVER (with the carrier), DELIVERED, DELIVERY_FAILED or "
                    + "RETURNED")
            String status,
            @Schema(example = "2", description = "Parcels in it; 0 when not recorded")
            int packageCount,
            Instant handedOverAt,
            @Schema(description = "When staff recorded the latest outcome; null while with the carrier")
            Instant outcomeAt,
            @Schema(example = "CUSTOMER_ABSENT", description = "Why a delivery failed: CUSTOMER_ABSENT, REFUSED, "
                    + "WRONG_ADDRESS, LOST, DAMAGED or OTHER; stays after a retry delivered it")
            String failureReason,
            @Schema(description = "WF-05 TH-1: what this shipment carried, line by line, and how much of each line a "
                    + "return opened now against this shipment (POST /api/v1/returns with this shipmentId) may claim. "
                    + "For the shipment made up from an order that left as a whole: the order's lines")
            List<ShipmentLine> lines) {
    }

    @Schema(name = "CustomerOrderShipmentLine")
    public record ShipmentLine(
            @Schema(description = "The order line (lines[].lineId), as a return's lines[].orderLineId names it")
            UUID orderLineId,
            String sku,
            @Schema(description = "Units of the line this shipment carried")
            int quantity,
            @Schema(description = "The most units of the line a return opened now against this shipment may claim: "
                    + "what the shipment delivered less what the shipment's other returns (and the line's returns in "
                    + "all) still claim - rejected, cancelled and expired returns claim nothing. The bound the return "
                    + "itself enforces (RETURN_QUANTITY_EXCEEDED). 0 means none can be claimed now: the shipment is "
                    + "not delivered, its return window has closed, the order takes no more returns on the portal, the "
                    + "account is not active (RETURN_CUSTOMER_NOT_ACTIVE), a "
                    + "return of this line is already open on this shipment (RETURN_LINE_ALREADY_OPEN), or every unit "
                    + "is claimed. Above 0 is a ceiling, not a promise: a line printed to the customer's design "
                    + "(designSnapshotId set) still comes back only for a named defect")
            int returnableQuantity,
            @Schema(description = "The name of the product the SKU belongs to, as on lines[]: the return form names "
                    + "what it returns without a lookup; null for a SKU the catalogue does not know")
            String productName,
            @Schema(description = "The SKU's own (variant) name, as on lines[]; null for an unknown SKU")
            String variantName) {
    }

    @Schema(name = "CustomerOrderCancellationRequest")
    public record CancellationRequest(
            @Schema(example = "PENDING", description = "PENDING, APPROVED or REJECTED") String status,
            @Schema(example = "CUSTOMER_REQUEST") String reasonCode,
            @Schema(description = "What the customer wrote") String note,
            Instant requestedAt,
            @Schema(description = "Set once Sales decided") Instant decidedAt,
            @Schema(description = "What Sales answered, e.g. why it was rejected") String decisionNote) {
    }

    @Schema(name = "CustomerOrderAllowedActions")
    public record AllowedActions(
            @Schema(description = "Cancel at once (POST /orders/{id}/cancellation answers 200)") boolean cancel,
            @Schema(description = "Ask for a cancellation (the same endpoint answers 202)") boolean requestCancellation) {
    }

    @Schema(name = "CustomerOrderLine")
    public record Line(
            UUID lineId,
            String sku,
            int quantity,
            BigDecimal unitPrice,
            BigDecimal lineTotal,
            @Schema(description = "Set for a line printed to the customer's design; null for stock goods")
            UUID designSnapshotId,
            Production production,
            @Schema(description = "4B-2 (14 BR-08): cartons ordered; quantity is cartons x unitsPerCarton pieces. Null "
                    + "for a line not ordered in cartons")
            Integer cartons,
            @Schema(description = "4B-2: pieces per carton fixed on the line")
            Integer unitsPerCarton,
            @Schema(description = "4B-3 (14 BR-21): the line's VAT rate; null on a line placed without VAT")
            BigDecimal taxRate,
            @Schema(description = "4B-3: the line's VAT, lineTotal x taxRate rounded to the dong")
            BigDecimal taxAmount,
            @Schema(description = "R5-3: the name of the design the SKU was made to; null for a SKU with no design")
            String designName,
            @Schema(description = "R5-3: a short-lived link showing that design's preview image; null when there is "
                    + "none")
            String previewUrl,
            @Schema(description = "The name of the product the SKU belongs to: the customer does not know their SKUs "
                    + "by code. Null for a SKU the catalogue does not know")
            String productName,
            @Schema(description = "The SKU's own (variant) name; null for an unknown SKU")
            String variantName,
            @Schema(description = "Task 3.1: what the design is printed with; null for a SKU with no design")
            LinePrintResponse print) {
    }

    @Schema(name = "CustomerOrderLineProduction")
    public record Production(
            @Schema(example = "DONE", description = "NOT_REQUIRED (stock goods), NOT_STARTED (before release), DONE "
                    + "(released: printed outside the system and in stock) or CANCELLED")
            String state,
            @Schema(description = "The line's units once released; 0 before")
            int goodQuantity) {
    }

    @Schema(name = "CustomerOrderTimelineEntry")
    public record TimelineEntry(
            String status,
            String statusGroup,
            Instant occurredAt,
            @Schema(example = "CUSTOMER_REQUEST", description = "Set only on the cancellation step")
            String reasonCode) {
    }
}
