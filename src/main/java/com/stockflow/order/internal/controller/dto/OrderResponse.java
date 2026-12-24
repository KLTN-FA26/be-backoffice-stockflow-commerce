package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * API representation of an order.
 *
 * <p>Money is flattened to {@code amount} plus {@code currency} rather than serialising
 * {@code Money} directly. JSON has no money type, and letting Jackson invent a shape for a value
 * object means the wire format changes whenever the record does.</p>
 */
@Schema(name = "Order")
public record OrderResponse(
        UUID orderId,

        @Schema(example = "SO-20260907-000431")
        String orderNumber,

        UUID customerId,

        @Schema(description = "The customer's registered name, so back-office staff who read the order (the "
                + "accountant has no customer permission) see whose it is, not an id. Set on the back-office order "
                + "list, the order detail and the credit-hold list; null elsewhere, and when the customer record is "
                + "gone")
        String customerName,

        @Schema(description = "The code the customer is known by (tax code, or KH + 8 characters of the id); set "
                + "where customerName is", example = "0312345678")
        String customerCode,

        @Schema(example = "PENDING_PAYMENT")
        String status,

        BigDecimal totalAmount,

        @Schema(example = "VND")
        String currency,

        List<Line> lines,

        @Schema(description = "When the order was placed - this order's created-timestamp equivalent")
        Instant placedAt,

        String createdBy,
        Instant lastModifiedAt,
        String lastModifiedBy,
        String contactName,
        String contactEmail,
        String contactPhone,
        Address shippingAddress,
        Address billingAddress,

        @Schema(description = "The warehouse the order was released from; null until released (SCRUM-423)")
        UUID warehouseId,

        Instant releasedAt,

        @Schema(description = "Set when the order is CANCELLED")
        Cancellation cancellation,

        @Schema(example = "ADDRESS", description = "Staff only. Set while ON_HOLD: CREDIT, PAYMENT, ADDRESS, "
                + "INVENTORY, CUSTOMER, FRAUD, OTHER (G3-2), or DELIVERY_FAILED on an order held before RTM-RETURNED "
                + "(a shipment coming back no longer holds the order: it is settled when its return receipt is "
                + "confirmed); null for a customer, who gets holdReasonPublic")
        String holdReason,

        @Schema(example = "PICKING", description = "Staff only. Where resolving the hold goes back to; null for a "
                + "credit hold")
        String statusBeforeHold,

        @Schema(example = "UNDER_REVIEW", description = "Set while ON_HOLD, for everyone: AWAITING_CREDIT_APPROVAL, "
                + "AWAITING_DELIVERY_DECISION (held for goods of a failed delivery, redelivery spec R1) or "
                + "UNDER_REVIEW - the wording a customer may read")
        String holdReasonPublic,

        @Schema(description = "What the coordinator wrote when holding it; staff only, null for a customer")
        String holdNote,

        @Schema(description = "When a package of the order was first completed: from then on it is returned, not "
                + "cancelled")
        Instant packedAt,

        @Schema(description = "When the first shipping carton of the order was labelled (4C-6; kltn-docs 08 BR-04); "
                + "null until then. From then on the order is not cancelled and its delivery address does not change "
                + "(17 §4.7, §4.8), so a client hides Cancel and the address change once it is set")
        Instant firstLabeledAt,

        @Schema(description = "When the order last became SHIPPED")
        Instant shippedAt,

        @Schema(description = "When every shipment had arrived (the order became DELIVERED)")
        Instant deliveredAt,

        @Schema(example = "CUSTOMER_ABSENT", description = "Set while DELIVERY_FAILED: CUSTOMER_ABSENT, REFUSED, "
                + "WRONG_ADDRESS, LOST, DAMAGED or OTHER")
        String deliveryFailureReason,

        Instant completedAt,
        Instant closedAt,

        @Schema(description = "The total less the units closed out of a partly fulfilled order")
        BigDecimal effectiveTotal,

        @Schema(description = "What the order itself knows must be paid before the goods may leave: 0 since 4B-10 - "
                + "the handover reads the contract's installments (GET /api/v1/installments/orders/{orderId}, "
                + "dueBeforeHandover)")
        BigDecimal amountDueBeforeHandover,

        @Schema(description = "The shipments handed to the carrier, oldest first (split shipments, G4-Q3)")
        List<Shipment> shipments,

        @Schema(description = "Sales allowed the order to ship in parts (PACK-PARTIAL): packing may complete part of "
                + "it, and part of it may be handed over. False by default; set with PUT "
                + "/orders/{orderId}/partial-shipment; null on rows that do not carry it")
        Boolean allowPartialShipment,

        @Schema(deprecated = true, description = "Always true: printing is done outside the system, so an order's "
                + "goods are in stock before it is released. Kept for clients that still read it; null on rows that "
                + "do not carry it")
        Boolean printLinesReady,

        @Schema(description = "4B-3: the total before tax - goods and fee lines; totalAmount is it plus taxAmount")
        BigDecimal netAmount,

        @Schema(description = "4B-3: the VAT of every line and fee line, each rounded to the dong; 0 for an order "
                + "placed without VAT")
        BigDecimal taxAmount,

        @Schema(description = "4B-3: the fee lines - a plate fee per SKU produced for the first time, the shipping fee")
        List<Fee> fees,

        @Schema(description = "R5-7: the quote the order was converted from; set on GET /orders/{orderId}, null "
                + "elsewhere and for an order no quote became")
        UUID sourceQuoteId,

        @Schema(example = "QT-20261109-0007", description = "R5-7: that quote's number; set where sourceQuoteId is")
        String sourceQuoteNumber,

        @Schema(description = "WF-05 F-1: when the order last became REFUNDED / PARTIALLY_REFUNDED; set on GET "
                + "/orders/{orderId} for staff, null elsewhere")
        Instant refundedAt,

        @Schema(description = "WF-05 F-1 (BE-34): what the order still waits for before it completes or closes - the "
                + "conditions the nightly settlement decides by, read from the same source. Set on GET /orders/{orderId} "
                + "for staff; null before anything of the order was delivered, and elsewhere")
        SettlementReadiness settlementReadiness,

        @Schema(description = "WF-05 Q-12: the order's optimistic-lock version, which POST "
                + "/orders/{orderId}/shipments/{shipmentId}/lost-closure takes back as `version` (409 when the order "
                + "changed meanwhile). Set on the back-office list, the detail and every write's answer; null where "
                + "it was not read")
        Long version,

        @Schema(description = "The code (prefix) of the warehouse the order was released from, beside warehouseId, so "
                + "the order names it without the warehouse list or warehouse-warehouses:READ. Set on the back-office "
                + "list, GET /orders/{orderId} for staff and the release's answer; null until released, and elsewhere",
                example = "HCM")
        String warehouseCode,

        @Schema(description = "That warehouse's name; set where warehouseCode is")
        String warehouseName,

        @Schema(description = "Audit bo-17: what has been paid on the order's installments - the paid of GET "
                + "/api/v1/installments/orders/{orderId}. " + PAYMENT_FIGURES)
        BigDecimal paidAmount,

        @Schema(description = "Audit bo-17: what the order's installments not cancelled still owe - the outstanding of "
                + "GET /api/v1/installments/orders/{orderId}. " + PAYMENT_FIGURES)
        BigDecimal outstandingAmount,

        @Schema(description = "Audit bo-17: what of outstandingAmount is past its due day on the business day of "
                + "today, every milestone included; overdue is worked out from the due day, there is no OVERDUE "
                + "status. 0 when nothing is overdue. " + PAYMENT_FIGURES)
        BigDecimal overdueAmount,

        @Schema(description = "D50: true when the company bears a fee kept with this order's cancellation or closure of "
                + "the rest - the accountant's \"Phí do công ty chịu\" badge on the list row; the amount is "
                + "feeBorneByCompany of GET /api/v1/installments/orders/{orderId}. Set on the back-office list only; "
                + "null elsewhere", nullable = true)
        Boolean feeBorneByCompany,

        @Schema(description = "LC-HUY / LC-SAUXEP: true once the first vehicle carrying the order was handed over. "
                + "From then the order cannot be cancelled and its delivery address cannot change (409 "
                + "ORDER_ALREADY_LOADING), so a client hides Cancel and the address change; until then both are open, "
                + "even once the order is packed")
        boolean loadingStarted,

        @Schema(description = "Flow audit L1: the warehouse Sales chose to ship the order from (PUT "
                + "/orders/{orderId}/shipping-warehouse) - not warehouseId, which is the one it was released from. Set "
                + "on GET /orders/{orderId} for staff; null until chosen, and elsewhere", nullable = true)
        UUID shippingWarehouseId,

        @Schema(description = "Its code (prefix); set where shippingWarehouseId is", nullable = true, example = "HCM")
        String shippingWarehouseCode,

        @Schema(description = "Its name; set where shippingWarehouseId is", nullable = true)
        String shippingWarehouseName,

        @Schema(description = "Flow audit L2 / L7: whether the warehouse may release the order now (Xuat kho), and "
                + "why not. Set on GET /orders/{orderId} for staff; null elsewhere", nullable = true)
        ReleaseReadiness releaseReadiness,

        @Schema(description = "Flow audit 2026-12-03 §6.4: the supplementary quotes applied to the order, oldest first; "
                + "set on GET /orders/{orderId}, empty elsewhere")
        List<com.stockflow.order.internal.service.OrderSupplementViews.Amendment> amendments,

        @Schema(description = "§6.5: the order's supplementary quote still open - nothing is sent or signed while it "
                + "is. Set on GET /orders/{orderId}; for a customer only once it was sent to them; null when none",
                nullable = true)
        com.stockflow.order.internal.service.OrderSupplementViews.OpenSupplement openSupplement,

        @Schema(description = "Audit C6: on an order ON_HOLD for PAYMENT (a voided receipt left its installment on "
                + "signing short), whether the installments due on signing are paid again now - resolving the hold "
                + "is refused until they are (409 ORDER_BALANCE_NOT_PAID). Set on GET /orders/{orderId} for staff "
                + "while holdReason is PAYMENT; null elsewhere", nullable = true)
        Boolean signingInstallmentsPaid
) {

    public OrderResponse {
        amendments = amendments == null ? List.of() : List.copyOf(amendments);
    }

    /** Without the PAYMENT hold's installment state (audit C6). */
    public OrderResponse(UUID orderId, String orderNumber, UUID customerId, String customerName, String customerCode,
                         String status, BigDecimal totalAmount, String currency, List<Line> lines, Instant placedAt,
                         String createdBy, Instant lastModifiedAt, String lastModifiedBy, String contactName,
                         String contactEmail, String contactPhone, Address shippingAddress, Address billingAddress,
                         UUID warehouseId, Instant releasedAt, Cancellation cancellation, String holdReason,
                         String statusBeforeHold, String holdReasonPublic, String holdNote, Instant packedAt,
                         Instant firstLabeledAt, Instant shippedAt, Instant deliveredAt, String deliveryFailureReason,
                         Instant completedAt, Instant closedAt, BigDecimal effectiveTotal,
                         BigDecimal amountDueBeforeHandover, List<Shipment> shipments, Boolean allowPartialShipment,
                         Boolean printLinesReady, BigDecimal netAmount, BigDecimal taxAmount, List<Fee> fees,
                         UUID sourceQuoteId, String sourceQuoteNumber, Instant refundedAt,
                         SettlementReadiness settlementReadiness, Long version, String warehouseCode,
                         String warehouseName, BigDecimal paidAmount, BigDecimal outstandingAmount,
                         BigDecimal overdueAmount, Boolean feeBorneByCompany, boolean loadingStarted,
                         UUID shippingWarehouseId, String shippingWarehouseCode, String shippingWarehouseName,
                         ReleaseReadiness releaseReadiness,
                         List<com.stockflow.order.internal.service.OrderSupplementViews.Amendment> amendments,
                         com.stockflow.order.internal.service.OrderSupplementViews.OpenSupplement openSupplement) {
        this(orderId, orderNumber, customerId, customerName, customerCode, status, totalAmount, currency, lines,
                placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail, contactPhone,
                shippingAddress, billingAddress, warehouseId, releasedAt, cancellation, holdReason, statusBeforeHold,
                holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt, deliveryFailureReason,
                completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, shipments, allowPartialShipment,
                printLinesReady, netAmount, taxAmount, fees, sourceQuoteId, sourceQuoteNumber, refundedAt,
                settlementReadiness, version, warehouseCode, warehouseName, paidAmount, outstandingAmount,
                overdueAmount, feeBorneByCompany, loadingStarted, shippingWarehouseId, shippingWarehouseCode,
                shippingWarehouseName, releaseReadiness, amendments, openSupplement, null);
    }

    /** This response with whether the installments due on signing are paid now, for a PAYMENT hold (audit C6). */
    public OrderResponse withSigningInstallmentsPaid(Boolean paid) {
        return new OrderResponse(orderId, orderNumber, customerId, customerName, customerCode, status, totalAmount,
                currency, lines, placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail,
                contactPhone, shippingAddress, billingAddress, warehouseId, releasedAt, cancellation, holdReason,
                statusBeforeHold, holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt,
                deliveryFailureReason, completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, shipments,
                allowPartialShipment, printLinesReady, netAmount, taxAmount, fees, sourceQuoteId, sourceQuoteNumber,
                refundedAt, settlementReadiness, version, warehouseCode, warehouseName, paidAmount, outstandingAmount,
                overdueAmount, feeBorneByCompany, loadingStarted, shippingWarehouseId, shippingWarehouseCode,
                shippingWarehouseName, releaseReadiness, amendments, openSupplement, paid);
    }

    /** Without the supplements (callers written before flow audit §6). */
    public OrderResponse(UUID orderId, String orderNumber, UUID customerId, String customerName, String customerCode,
                         String status, BigDecimal totalAmount, String currency, List<Line> lines, Instant placedAt,
                         String createdBy, Instant lastModifiedAt, String lastModifiedBy, String contactName,
                         String contactEmail, String contactPhone, Address shippingAddress, Address billingAddress,
                         UUID warehouseId, Instant releasedAt, Cancellation cancellation, String holdReason,
                         String statusBeforeHold, String holdReasonPublic, String holdNote, Instant packedAt,
                         Instant firstLabeledAt, Instant shippedAt, Instant deliveredAt, String deliveryFailureReason,
                         Instant completedAt, Instant closedAt, BigDecimal effectiveTotal,
                         BigDecimal amountDueBeforeHandover, List<Shipment> shipments, Boolean allowPartialShipment,
                         Boolean printLinesReady, BigDecimal netAmount, BigDecimal taxAmount, List<Fee> fees,
                         UUID sourceQuoteId, String sourceQuoteNumber, Instant refundedAt,
                         SettlementReadiness settlementReadiness, Long version, String warehouseCode,
                         String warehouseName, BigDecimal paidAmount, BigDecimal outstandingAmount,
                         BigDecimal overdueAmount, Boolean feeBorneByCompany, boolean loadingStarted,
                         UUID shippingWarehouseId, String shippingWarehouseCode, String shippingWarehouseName,
                         ReleaseReadiness releaseReadiness) {
        this(orderId, orderNumber, customerId, customerName, customerCode, status, totalAmount, currency, lines,
                placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail, contactPhone,
                shippingAddress, billingAddress, warehouseId, releasedAt, cancellation, holdReason, statusBeforeHold,
                holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt, deliveryFailureReason,
                completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, shipments, allowPartialShipment,
                printLinesReady, netAmount, taxAmount, fees, sourceQuoteId, sourceQuoteNumber, refundedAt,
                settlementReadiness, version, warehouseCode, warehouseName, paidAmount, outstandingAmount,
                overdueAmount, feeBorneByCompany, loadingStarted, shippingWarehouseId, shippingWarehouseCode,
                shippingWarehouseName, releaseReadiness, List.of(), null);
    }

    /** This response with the order's supplements (§6.4-§6.5), as its detail shows them. */
    public OrderResponse withSupplements(
            List<com.stockflow.order.internal.service.OrderSupplementViews.Amendment> applied,
            com.stockflow.order.internal.service.OrderSupplementViews.OpenSupplement open) {
        return new OrderResponse(orderId, orderNumber, customerId, customerName, customerCode, status, totalAmount,
                currency, lines, placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail,
                contactPhone, shippingAddress, billingAddress, warehouseId, releasedAt, cancellation, holdReason,
                statusBeforeHold, holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt,
                deliveryFailureReason, completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, shipments,
                allowPartialShipment, printLinesReady, netAmount, taxAmount, fees, sourceQuoteId, sourceQuoteNumber,
                refundedAt, settlementReadiness, version, warehouseCode, warehouseName, paidAmount, outstandingAmount,
                overdueAmount, feeBorneByCompany, loadingStarted, shippingWarehouseId, shippingWarehouseCode,
                shippingWarehouseName, releaseReadiness, applied, open, signingInstallmentsPaid);
    }

    /**
     * Whether {@code POST /orders/{orderId}/release} would pass its checks now - the same routing and checks, answered
     * rather than thrown. Warnings (an overdue customer) never make it false.
     *
     * @param reason        null when releasable; else the release's refusal code - ORDER_STOCK_NOT_HELD,
     *                      DELIVERY_BATCH_NOT_NEXT, DELIVERY_BATCH_ALL_RELEASED, DELIVERY_FAILURE_DECISION_PENDING,
     *                      DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT, DELIVERY_FAILURE_BATCH_IN_FLIGHT,
     *                      ORDER_PRINT_GOODS_NOT_RECEIVED, ORDER_INVALID_TRANSITION - or ORDER_NOT_CONFIRMED,
     *                      ORDER_ON_HOLD, ORDER_STATUS_NOT_RELEASABLE, NO_SHIPPING_WAREHOUSE
     * @param kind          ORDER, BATCH, REDELIVERY or REDELIVERY_WITH_NEXT_BATCH (as release-warnings' plan); null
     *                      before the routing is reached
     * @param neededCartons the cartons of the batch it would release (of the whole order for ORDER); null when not
     *                      counted
     * @param heldCartons   of them, held at the shipping warehouse; null when not counted
     */
    @Schema(name = "OrderReleaseReadiness")
    public record ReleaseReadiness(boolean releasable, String reason, String kind, UUID deliveryBatchId,
                                   Integer batchSeq, Integer neededCartons, Integer heldCartons) {
    }

    /** Without the shipping warehouse and the release readiness (callers written before the flow audit). */
    public OrderResponse(UUID orderId, String orderNumber, UUID customerId, String customerName, String customerCode,
                         String status, BigDecimal totalAmount, String currency, List<Line> lines, Instant placedAt,
                         String createdBy, Instant lastModifiedAt, String lastModifiedBy, String contactName,
                         String contactEmail, String contactPhone, Address shippingAddress, Address billingAddress,
                         UUID warehouseId, Instant releasedAt, Cancellation cancellation, String holdReason,
                         String statusBeforeHold, String holdReasonPublic, String holdNote, Instant packedAt,
                         Instant firstLabeledAt, Instant shippedAt, Instant deliveredAt, String deliveryFailureReason,
                         Instant completedAt, Instant closedAt, BigDecimal effectiveTotal,
                         BigDecimal amountDueBeforeHandover, List<Shipment> shipments, Boolean allowPartialShipment,
                         Boolean printLinesReady, BigDecimal netAmount, BigDecimal taxAmount, List<Fee> fees,
                         UUID sourceQuoteId, String sourceQuoteNumber, Instant refundedAt,
                         SettlementReadiness settlementReadiness, Long version, String warehouseCode,
                         String warehouseName, BigDecimal paidAmount, BigDecimal outstandingAmount,
                         BigDecimal overdueAmount, Boolean feeBorneByCompany, boolean loadingStarted) {
        this(orderId, orderNumber, customerId, customerName, customerCode, status, totalAmount, currency, lines,
                placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail, contactPhone,
                shippingAddress, billingAddress, warehouseId, releasedAt, cancellation, holdReason, statusBeforeHold,
                holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt, deliveryFailureReason,
                completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, shipments, allowPartialShipment,
                printLinesReady, netAmount, taxAmount, fees, sourceQuoteId, sourceQuoteNumber, refundedAt,
                settlementReadiness, version, warehouseCode, warehouseName, paidAmount, outstandingAmount,
                overdueAmount, feeBorneByCompany, loadingStarted, null, null, null, null);
    }

    /** This response naming the shipping warehouse Sales chose (L1); nulls for none. */
    public OrderResponse withShippingWarehouse(UUID id, String code, String name) {
        return new OrderResponse(orderId, orderNumber, customerId, customerName, customerCode, status, totalAmount,
                currency, lines, placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail,
                contactPhone, shippingAddress, billingAddress, warehouseId, releasedAt, cancellation, holdReason,
                statusBeforeHold, holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt,
                deliveryFailureReason, completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, shipments,
                allowPartialShipment, printLinesReady, netAmount, taxAmount, fees, sourceQuoteId, sourceQuoteNumber,
                refundedAt, settlementReadiness, version, warehouseCode, warehouseName, paidAmount, outstandingAmount,
                overdueAmount, feeBorneByCompany, loadingStarted, id, code, name, releaseReadiness, amendments,
                openSupplement, signingInstallmentsPaid);
    }

    /** This response with whether the warehouse may release the order now (L2 / L7). */
    public OrderResponse withReleaseReadiness(ReleaseReadiness readiness) {
        return new OrderResponse(orderId, orderNumber, customerId, customerName, customerCode, status, totalAmount,
                currency, lines, placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail,
                contactPhone, shippingAddress, billingAddress, warehouseId, releasedAt, cancellation, holdReason,
                statusBeforeHold, holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt,
                deliveryFailureReason, completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, shipments,
                allowPartialShipment, printLinesReady, netAmount, taxAmount, fees, sourceQuoteId, sourceQuoteNumber,
                refundedAt, settlementReadiness, version, warehouseCode, warehouseName, paidAmount, outstandingAmount,
                overdueAmount, feeBorneByCompany, loadingStarted, shippingWarehouseId, shippingWarehouseCode,
                shippingWarehouseName, readiness, amendments, openSupplement, signingInstallmentsPaid);
    }
    /** Without loadingStarted (callers written before LC-HUY): no carton of the order is on a truck. */
    public OrderResponse(UUID orderId,
                         String orderNumber,
                         UUID customerId,
                         String customerName,
                         String customerCode,
                         String status,
                         BigDecimal totalAmount,
                         String currency,
                         List<Line> lines,
                         Instant placedAt,
                         String createdBy,
                         Instant lastModifiedAt,
                         String lastModifiedBy,
                         String contactName,
                         String contactEmail,
                         String contactPhone,
                         Address shippingAddress,
                         Address billingAddress,
                         UUID warehouseId,
                         Instant releasedAt,
                         Cancellation cancellation,
                         String holdReason,
                         String statusBeforeHold,
                         String holdReasonPublic,
                         String holdNote,
                         Instant packedAt,
                         Instant firstLabeledAt,
                         Instant shippedAt,
                         Instant deliveredAt,
                         String deliveryFailureReason,
                         Instant completedAt,
                         Instant closedAt,
                         BigDecimal effectiveTotal,
                         BigDecimal amountDueBeforeHandover,
                         List<Shipment> shipments,
                         Boolean allowPartialShipment,
                         Boolean printLinesReady,
                         BigDecimal netAmount,
                         BigDecimal taxAmount,
                         List<Fee> fees,
                         UUID sourceQuoteId,
                         String sourceQuoteNumber,
                         Instant refundedAt,
                         SettlementReadiness settlementReadiness,
                         Long version,
                         String warehouseCode,
                         String warehouseName,
                         BigDecimal paidAmount,
                         BigDecimal outstandingAmount,
                         BigDecimal overdueAmount,
                         Boolean feeBorneByCompany) {
        this(orderId, orderNumber, customerId, customerName, customerCode, status, totalAmount, currency, lines, placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail, contactPhone, shippingAddress, billingAddress, warehouseId, releasedAt, cancellation, holdReason, statusBeforeHold, holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt, deliveryFailureReason, completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, shipments, allowPartialShipment, printLinesReady, netAmount, taxAmount, fees, sourceQuoteId, sourceQuoteNumber, refundedAt, settlementReadiness, version, warehouseCode, warehouseName, paidAmount, outstandingAmount, overdueAmount, feeBorneByCompany, false);
    }


    /** When the three payment figures are set, and why they are null otherwise. */
    static final String PAYMENT_FIGURES = "Set on the back-office order list only, for a caller who also reads "
            + "installments (payment-installments:READ). Null on every other answer (GET /orders/{orderId} included: "
            + "its installments are GET /api/v1/installments/orders/{orderId}), for a caller who does not read "
            + "installments, and for an order with no installments yet (no contract signed): such an order has no "
            + "figures, which is not the same as owing nothing, so it is null rather than 0.";

    /** Without the payment figures: what was answered before audit bo-17. */
    public OrderResponse(UUID orderId, String orderNumber, UUID customerId, String customerName, String customerCode,
                         String status, BigDecimal totalAmount, String currency, List<Line> lines, Instant placedAt,
                         String createdBy, Instant lastModifiedAt, String lastModifiedBy, String contactName,
                         String contactEmail, String contactPhone, Address shippingAddress, Address billingAddress,
                         UUID warehouseId, Instant releasedAt, Cancellation cancellation, String holdReason,
                         String statusBeforeHold, String holdReasonPublic, String holdNote, Instant packedAt,
                         Instant firstLabeledAt, Instant shippedAt, Instant deliveredAt, String deliveryFailureReason,
                         Instant completedAt, Instant closedAt, BigDecimal effectiveTotal,
                         BigDecimal amountDueBeforeHandover, List<Shipment> shipments, Boolean allowPartialShipment,
                         Boolean printLinesReady, BigDecimal netAmount, BigDecimal taxAmount, List<Fee> fees,
                         UUID sourceQuoteId, String sourceQuoteNumber, Instant refundedAt,
                         SettlementReadiness settlementReadiness, Long version, String warehouseCode,
                         String warehouseName) {
        this(orderId, orderNumber, customerId, customerName, customerCode, status, totalAmount, currency, lines,
                placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail, contactPhone,
                shippingAddress, billingAddress, warehouseId, releasedAt, cancellation, holdReason, statusBeforeHold,
                holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt, deliveryFailureReason,
                completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, shipments, allowPartialShipment,
                printLinesReady, netAmount, taxAmount, fees, sourceQuoteId, sourceQuoteNumber, refundedAt,
                settlementReadiness, version, warehouseCode, warehouseName, null, null, null, null);
    }

    /**
     * This response with the order's payment figures (audit bo-17); all three null for an order without installments.
     */
    public OrderResponse withPayment(BigDecimal paid, BigDecimal outstanding, BigDecimal overdue) {
        return new OrderResponse(orderId, orderNumber, customerId, customerName, customerCode, status, totalAmount,
                currency, lines, placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail,
                contactPhone, shippingAddress, billingAddress, warehouseId, releasedAt, cancellation, holdReason,
                statusBeforeHold, holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt,
                deliveryFailureReason, completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, shipments,
                allowPartialShipment, printLinesReady, netAmount, taxAmount, fees, sourceQuoteId, sourceQuoteNumber,
                refundedAt, settlementReadiness, version, warehouseCode, warehouseName, paid, outstanding, overdue,
                feeBorneByCompany, loadingStarted, shippingWarehouseId, shippingWarehouseCode, shippingWarehouseName, releaseReadiness, amendments, openSupplement, signingInstallmentsPaid);
    }

    /**
     * This response without what the order is worth: totals, tax, fees, line prices, shipment values, the amounts kept
     * on a cancellation and the settlement conditions. For a back-office reader who does not read installments - the
     * warehouse manager and the Production Coordinator (kltn-docs 00 §2.1) - for whom the order is goods and dates, as
     * the payment figures already are (audit bo-17). Quantities, tax rates and everything else stay.
     */
    public OrderResponse withoutMoney() {
        List<Line> priceless = lines == null ? null : lines.stream().map(l -> new Line(l.lineId(), l.sku(),
                l.quantity(), null, null, l.reservationIds(), l.designSnapshotId(), l.designChecksum(),
                l.shippedQuantity(), l.deliveredQuantity(), l.cancelledQuantity(), l.requestedDeliveryDate(),
                l.cartons(), l.unitsPerCarton(), l.taxRate(), null, l.designName(), l.previewUrl(), null, l.print()))
                .toList();
        List<Shipment> unvalued = shipments == null ? null : shipments.stream().map(s -> new Shipment(s.shipmentId(),
                s.status(), null, s.handedOverAt(), s.outcomeAt(), s.failureReason(), s.lines(), s.lostClosable(),
                s.deliveryBatchId()))
                .toList();
        Cancellation cancelled = cancellation == null ? null : new Cancellation(cancellation.reasonCode(),
                cancellation.reason(), null, cancellation.feeReason(), cancellation.feeDetail(), null,
                cancellation.feeBearer());
        return new OrderResponse(orderId, orderNumber, customerId, customerName, customerCode, status, null,
                currency, priceless, placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail,
                contactPhone, shippingAddress, billingAddress, warehouseId, releasedAt, cancelled, holdReason,
                statusBeforeHold, holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt,
                deliveryFailureReason, completedAt, closedAt, null, null, unvalued,
                allowPartialShipment, printLinesReady, null, null, null, sourceQuoteId, sourceQuoteNumber,
                refundedAt, null, version, warehouseCode, warehouseName, null, null, null, feeBorneByCompany, loadingStarted, shippingWarehouseId, shippingWarehouseCode, shippingWarehouseName, releaseReadiness,
                // An amendment's totals are money too.
                amendments.stream().map(a -> new com.stockflow.order.internal.service.OrderSupplementViews.Amendment(
                        a.supplementQuoteId(), a.supplementNumber(), a.appliedAt(), null, null, a.contractRevision()))
                        .toList(), openSupplement, signingInstallmentsPaid);
    }

    /** This response with the fee-bearer badge of the back-office list (D50). */
    public OrderResponse withFeeBorneByCompany(boolean borneByCompany) {
        return new OrderResponse(orderId, orderNumber, customerId, customerName, customerCode, status, totalAmount,
                currency, lines, placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail,
                contactPhone, shippingAddress, billingAddress, warehouseId, releasedAt, cancellation, holdReason,
                statusBeforeHold, holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt,
                deliveryFailureReason, completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, shipments,
                allowPartialShipment, printLinesReady, netAmount, taxAmount, fees, sourceQuoteId, sourceQuoteNumber,
                refundedAt, settlementReadiness, version, warehouseCode, warehouseName, paidAmount, outstandingAmount,
                overdueAmount, borneByCompany, loadingStarted, shippingWarehouseId, shippingWarehouseCode, shippingWarehouseName, releaseReadiness, amendments, openSupplement, signingInstallmentsPaid);
    }

    /** Without the version: what was answered before WF-05 Q-12. */
    public OrderResponse(UUID orderId, String orderNumber, UUID customerId, String customerName, String customerCode,
                         String status, BigDecimal totalAmount, String currency, List<Line> lines, Instant placedAt,
                         String createdBy, Instant lastModifiedAt, String lastModifiedBy, String contactName,
                         String contactEmail, String contactPhone, Address shippingAddress, Address billingAddress,
                         UUID warehouseId, Instant releasedAt, Cancellation cancellation, String holdReason,
                         String statusBeforeHold, String holdReasonPublic, String holdNote, Instant packedAt,
                         Instant firstLabeledAt, Instant shippedAt, Instant deliveredAt, String deliveryFailureReason,
                         Instant completedAt, Instant closedAt, BigDecimal effectiveTotal,
                         BigDecimal amountDueBeforeHandover, List<Shipment> shipments, Boolean allowPartialShipment,
                         Boolean printLinesReady, BigDecimal netAmount, BigDecimal taxAmount, List<Fee> fees,
                         UUID sourceQuoteId, String sourceQuoteNumber, Instant refundedAt,
                         SettlementReadiness settlementReadiness) {
        this(orderId, orderNumber, customerId, customerName, customerCode, status, totalAmount, currency, lines,
                placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail, contactPhone,
                shippingAddress, billingAddress, warehouseId, releasedAt, cancellation, holdReason, statusBeforeHold,
                holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt, deliveryFailureReason,
                completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, shipments, allowPartialShipment,
                printLinesReady, netAmount, taxAmount, fees, sourceQuoteId, sourceQuoteNumber, refundedAt,
                settlementReadiness, null, null, null);
    }

    /** This response with whether a carton of the order is on a truck (LC-HUY / LC-SAUXEP). */
    public OrderResponse withLoadingStarted(boolean started) {
        return new OrderResponse(orderId, orderNumber, customerId, customerName, customerCode, status, totalAmount,
                currency, lines, placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail,
                contactPhone, shippingAddress, billingAddress, warehouseId, releasedAt, cancellation, holdReason,
                statusBeforeHold, holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt,
                deliveryFailureReason, completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, shipments,
                allowPartialShipment, printLinesReady, netAmount, taxAmount, fees, sourceQuoteId, sourceQuoteNumber,
                refundedAt, settlementReadiness, version, warehouseCode, warehouseName, paidAmount, outstandingAmount,
                overdueAmount, feeBorneByCompany, started, shippingWarehouseId, shippingWarehouseCode, shippingWarehouseName, releaseReadiness, amendments, openSupplement, signingInstallmentsPaid);
    }

    /** This response with the order's version. */
    public OrderResponse withVersion(Long version) {
        return new OrderResponse(orderId, orderNumber, customerId, customerName, customerCode, status, totalAmount,
                currency, lines, placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail,
                contactPhone, shippingAddress, billingAddress, warehouseId, releasedAt, cancellation, holdReason,
                statusBeforeHold, holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt,
                deliveryFailureReason, completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, shipments,
                allowPartialShipment, printLinesReady, netAmount, taxAmount, fees, sourceQuoteId, sourceQuoteNumber,
                refundedAt, settlementReadiness, version, warehouseCode, warehouseName, paidAmount, outstandingAmount,
                overdueAmount, feeBorneByCompany, loadingStarted, shippingWarehouseId, shippingWarehouseCode, shippingWarehouseName, releaseReadiness, amendments, openSupplement, signingInstallmentsPaid);
    }

    /** This response naming its warehouse: {@code code} and {@code name} of {@code warehouseId}, or nulls. */
    public OrderResponse withWarehouse(String code, String name) {
        return new OrderResponse(orderId, orderNumber, customerId, customerName, customerCode, status, totalAmount,
                currency, lines, placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail,
                contactPhone, shippingAddress, billingAddress, warehouseId, releasedAt, cancellation, holdReason,
                statusBeforeHold, holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt,
                deliveryFailureReason, completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, shipments,
                allowPartialShipment, printLinesReady, netAmount, taxAmount, fees, sourceQuoteId, sourceQuoteNumber,
                refundedAt, settlementReadiness, version, code, name, paidAmount, outstandingAmount, overdueAmount, feeBorneByCompany, loadingStarted, shippingWarehouseId, shippingWarehouseCode, shippingWarehouseName, releaseReadiness, amendments, openSupplement, signingInstallmentsPaid);
    }

    /**
     * F-1. {@code branch}: COMPLETION (DELIVERED, or a claim open on it), REFUND_CLOSE (REFUNDED / PARTIALLY_REFUNDED,
     * closing from the refund branch, and - WF-05 BE-45 - RETURNED / PARTIALLY_FULFILLED ended by the carrier, closing
     * without a refund) or NONE. {@code blockers}: NOT_DELIVERED, RETURN_WINDOW_OPEN, OWING, OPEN_RETURN,
     * SHIPMENT_UNINVOICED, SHIPPING_FEE_UNINVOICED, REFUND_OUTSTANDING, COMPLETION_HELD - parse tolerantly; a COMPLETED
     * order lists what keeps it from closing (OWING, OPEN_RETURN, REFUND_OUTSTANDING, COMPLETION_HELD) with branch NONE,
     * so render them whatever the branch. {@code shippingFeeUninvoiced} / SHIPPING_FEE_UNINVOICED: the rest of the
     * order's fees - shipping fee and plate fee (BE-62) - is not on an issued invoice. {@code returnAdjustmentUnissued}
     * is information only (Q-16): a return's decrease adjustment not issued yet never keeps the order open.
     * {@code deliveryReductionUnissued} (audit r3 EINV-7) is information only too: a reduction for a delivery that did
     * not happen - a shipment's invoice reduced to nothing, or the waived shipping fee taken off the rest invoice - is
     * drawn up and the accountant has not issued it yet.
     * {@code failedDeliveryUnreducedShipmentIds} (BE #423) is information only too: shipments not delivered now -
     * corrected to a failure, or brought back - whose issued invoice still stands and that no reduction was drawn up
     * for; the accountant reduces it ("Lập bản giảm do giao thất bại", or on the provider's portal).
     * {@code completionHoldable}: Sales may pause the completion ("Giữ hoàn tất") now - the rule the hold endpoint
     * applies, false while a pause is on.
     */
    public record SettlementReadiness(String branch, Integer returnWindowDays, Instant returnWindowEndsAt,
                                      boolean owing, boolean openReturn, List<UUID> uninvoicedShipmentIds,
                                      boolean shippingFeeUninvoiced, boolean refundOutstanding, boolean completionHeld,
                                      boolean returnAdjustmentUnissued, Instant completesAt, Instant closesAt,
                                      List<String> blockers, boolean completionHoldable,
                                      boolean deliveryReductionUnissued,
                                      List<UUID> failedDeliveryUnreducedShipmentIds) {
    }

    /** This response with F-1's facts, as the order's detail shows them to staff. */
    public OrderResponse withSettlement(Instant refunded, SettlementReadiness readiness) {
        return new OrderResponse(orderId, orderNumber, customerId, customerName, customerCode, status, totalAmount,
                currency, lines, placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail,
                contactPhone, shippingAddress, billingAddress, warehouseId, releasedAt, cancellation, holdReason,
                statusBeforeHold, holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt,
                deliveryFailureReason, completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, shipments,
                allowPartialShipment, printLinesReady, netAmount, taxAmount, fees, sourceQuoteId, sourceQuoteNumber,
                refunded, readiness, version, warehouseCode, warehouseName, paidAmount, outstandingAmount,
                overdueAmount, feeBorneByCompany, loadingStarted, shippingWarehouseId, shippingWarehouseCode, shippingWarehouseName, releaseReadiness, amendments, openSupplement, signingInstallmentsPaid);
    }

    /** With the quote it came from, without F-1's facts. */
    public OrderResponse(UUID orderId, String orderNumber, UUID customerId, String customerName, String customerCode,
                         String status, BigDecimal totalAmount, String currency, List<Line> lines, Instant placedAt,
                         String createdBy, Instant lastModifiedAt, String lastModifiedBy, String contactName,
                         String contactEmail, String contactPhone, Address shippingAddress, Address billingAddress,
                         UUID warehouseId, Instant releasedAt, Cancellation cancellation, String holdReason,
                         String statusBeforeHold, String holdReasonPublic, String holdNote, Instant packedAt,
                         Instant firstLabeledAt, Instant shippedAt, Instant deliveredAt, String deliveryFailureReason,
                         Instant completedAt, Instant closedAt, BigDecimal effectiveTotal,
                         BigDecimal amountDueBeforeHandover, List<Shipment> shipments, Boolean allowPartialShipment,
                         Boolean printLinesReady, BigDecimal netAmount, BigDecimal taxAmount, List<Fee> fees,
                         UUID sourceQuoteId, String sourceQuoteNumber) {
        this(orderId, orderNumber, customerId, customerName, customerCode, status, totalAmount, currency, lines,
                placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail, contactPhone,
                shippingAddress, billingAddress, warehouseId, releasedAt, cancellation, holdReason, statusBeforeHold,
                holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt, deliveryFailureReason,
                completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, shipments, allowPartialShipment,
                printLinesReady, netAmount, taxAmount, fees, sourceQuoteId, sourceQuoteNumber, null, null);
    }

    /** Without the quote it came from: every list and every write answers so. */
    public OrderResponse(UUID orderId, String orderNumber, UUID customerId, String customerName, String customerCode,
                         String status, BigDecimal totalAmount, String currency, List<Line> lines, Instant placedAt,
                         String createdBy, Instant lastModifiedAt, String lastModifiedBy, String contactName,
                         String contactEmail, String contactPhone, Address shippingAddress, Address billingAddress,
                         UUID warehouseId, Instant releasedAt, Cancellation cancellation, String holdReason,
                         String statusBeforeHold, String holdReasonPublic, String holdNote, Instant packedAt,
                         Instant firstLabeledAt, Instant shippedAt, Instant deliveredAt, String deliveryFailureReason,
                         Instant completedAt, Instant closedAt, BigDecimal effectiveTotal,
                         BigDecimal amountDueBeforeHandover, List<Shipment> shipments, Boolean allowPartialShipment,
                         Boolean printLinesReady, BigDecimal netAmount, BigDecimal taxAmount, List<Fee> fees) {
        this(orderId, orderNumber, customerId, customerName, customerCode, status, totalAmount, currency, lines,
                placedAt, createdBy, lastModifiedAt, lastModifiedBy, contactName, contactEmail, contactPhone,
                shippingAddress, billingAddress, warehouseId, releasedAt, cancellation, holdReason, statusBeforeHold,
                holdReasonPublic, holdNote, packedAt, firstLabeledAt, shippedAt, deliveredAt, deliveryFailureReason,
                completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, shipments, allowPartialShipment,
                printLinesReady, netAmount, taxAmount, fees, null, null);
    }

    /**
     * A fee line with its VAT (14 BR-17, BR-20, BR-21); a CARTON_SURCHARGE with its surcharge per carton, reason and
     * cartons (pricing round 2 item 7), null on every other kind.
     */
    public record Fee(String kind, String sku, BigDecimal amount, BigDecimal taxRate, BigDecimal taxAmount,
                      @Schema(nullable = true) BigDecimal cartonSurchargePerCarton,
                      @Schema(nullable = true) String cartonSurchargeReason, @Schema(nullable = true) Integer cartons) {

        public Fee(String kind, String sku, BigDecimal amount, BigDecimal taxRate, BigDecimal taxAmount) {
            this(kind, sku, amount, taxRate, taxAmount, null, null, null);
        }
    }

    @Schema(name = "OrderShipment")
    public record Shipment(
            UUID shipmentId,
            @Schema(example = "HANDED_OVER", description = "HANDED_OVER, DELIVERED, DELIVERY_FAILED or RETURNED")
            String status,
            @Schema(description = "The goods' value at the order's prices") BigDecimal amount,
            Instant handedOverAt,
            Instant outcomeAt,
            String failureReason,
            List<ShipmentLine> lines,
            @Schema(description = "WF-05 F-5: Sales may close it as lost now (it failed as LOST, or came back from the "
                    + "carrier with no return receipt, and its units are still on it); false once closed")
            boolean lostClosable,
            @Schema(description = "The delivery batch (Dợt, GET /orders/{id}/delivery-batches batchId) this shipment "
                    + "leaves for; null when unknown")
            UUID deliveryBatchId) {

        /** Without the delivery batch: callers written before it. */
        public Shipment(UUID shipmentId, String status, BigDecimal amount, Instant handedOverAt, Instant outcomeAt,
                        String failureReason, List<ShipmentLine> lines, boolean lostClosable) {
            this(shipmentId, status, amount, handedOverAt, outcomeAt, failureReason, lines, lostClosable, null);
        }
    }

    @Schema(name = "OrderShipmentLine")
    public record ShipmentLine(UUID lineId, int quantity) {
    }

    @Schema(name = "OrderCancellation")
    public record Cancellation(
            @Schema(example = "CUSTOMER_REQUEST") String reasonCode,
            String reason,
            @Schema(description = "Kept from the money received for work already done") BigDecimal retainedAmount,
            @Schema(description = "Why an agreed amount was kept (decision Q2)") String feeReason,
            @Schema(description = "What was agreed") String feeDetail,
            @Schema(description = "The agreed amount; above retainedAmount the rest is owed as a receivable")
            BigDecimal feeAmount,
            @Schema(description = "D46, D50: who bears the fee kept - the customer is charged it, or the company bears it (the "
                    + "customer is charged nothing and the order's refund is as if no fee was kept). Null when no fee "
                    + "was kept, and on the customer's own view", nullable = true)
            String feeBearer) {

        /** Without the bearer (D50). */
        public Cancellation(String reasonCode, String reason, BigDecimal retainedAmount, String feeReason,
                            String feeDetail, BigDecimal feeAmount) {
            this(reasonCode, reason, retainedAmount, feeReason, feeDetail, feeAmount, null);
        }
    }

    public record Address(String recipientName, String phone, String line1, String line2,
                          String wardCode, String wardName, String provinceCode,
                          String provinceName, String countryCode, String postalCode) {
    }

    @Schema(name = "OrderLine")
    public record Line(
            UUID lineId,
            String sku,
            int quantity,
            BigDecimal unitPrice,
            BigDecimal lineTotal,

            @Schema(description = "The stock holds backing this line - one per lot it is drawn from")
            List<UUID> reservationIds,
            UUID designSnapshotId,
            String designChecksum,

            @Schema(description = "Units in shipments still with the carrier or the customer; a carton that went missing "
                    + "and goes out again with a make-up delivery counts once")
            Integer shippedQuantity,

            @Schema(description = "Units the customer received: of a delivery with exceptions, the cartons received")
            Integer deliveredQuantity,

            @Schema(description = "Units closed out of a partly fulfilled order: they will not be delivered")
            Integer cancelledQuantity,

            @Schema(description = "SCRUM-502: the date the customer asked to receive this print line, from its quote. "
                    + "Null when none was asked or for a stock line")
            java.time.LocalDate requestedDeliveryDate,

            @Schema(description = "4B-2: cartons ordered; quantity is cartons x unitsPerCarton pieces. Null for a line "
                    + "not ordered in cartons")
            Integer cartons,

            @Schema(description = "4B-2: pieces per carton fixed on the line when it was quoted")
            Integer unitsPerCarton,

            @Schema(description = "4B-3: the VAT rate fixed on the line, a percentage; null for a line without VAT")
            BigDecimal taxRate,

            @Schema(description = "4B-3: the line's VAT, rounded to the dong; null for a line without VAT")
            BigDecimal taxAmount,

            @Schema(description = "R5-3: the name of the design the customer's SKU was made to; set on GET "
                    + "/orders/{orderId}, null elsewhere and for a SKU with no design")
            String designName,

            @Schema(description = "R5-3: a short-lived link showing that design's preview image; null when there is "
                    + "none")
            String previewUrl,

            @Schema(description = "F3: the price of one carton, unitPrice x unitsPerCarton; null for a line not in "
                    + "cartons and where prices are not shown")
            BigDecimal cartonPrice,

            @Schema(description = "Task 3.1: what the SKU's approved design is printed with; set on GET "
                    + "/orders/{orderId}, null elsewhere and for a SKU with no design. Descriptive, never priced")
            LinePrintResponse print
    ) {

        /** Without the print facts. */
        public Line(UUID lineId, String sku, int quantity, BigDecimal unitPrice, BigDecimal lineTotal,
                    List<UUID> reservationIds, UUID designSnapshotId, String designChecksum, Integer shippedQuantity,
                    Integer deliveredQuantity, Integer cancelledQuantity, java.time.LocalDate requestedDeliveryDate,
                    Integer cartons, Integer unitsPerCarton, BigDecimal taxRate, BigDecimal taxAmount,
                    String designName, String previewUrl, BigDecimal cartonPrice) {
            this(lineId, sku, quantity, unitPrice, lineTotal, reservationIds, designSnapshotId, designChecksum,
                    shippedQuantity, deliveredQuantity, cancelledQuantity, requestedDeliveryDate, cartons,
                    unitsPerCarton, taxRate, taxAmount, designName, previewUrl, cartonPrice, null);
        }

        /** Without the print facts, the carton price worked out from the price of a piece and the pieces per carton. */
        public Line(UUID lineId, String sku, int quantity, BigDecimal unitPrice, BigDecimal lineTotal,
                    List<UUID> reservationIds, UUID designSnapshotId, String designChecksum, Integer shippedQuantity,
                    Integer deliveredQuantity, Integer cancelledQuantity, java.time.LocalDate requestedDeliveryDate,
                    Integer cartons, Integer unitsPerCarton, BigDecimal taxRate, BigDecimal taxAmount,
                    String designName, String previewUrl, LinePrintResponse print) {
            this(lineId, sku, quantity, unitPrice, lineTotal, reservationIds, designSnapshotId, designChecksum,
                    shippedQuantity, deliveredQuantity, cancelledQuantity, requestedDeliveryDate, cartons,
                    unitsPerCarton, taxRate, taxAmount, designName, previewUrl,
                    unitPrice == null || unitsPerCarton == null || cartons == null ? null
                            : unitPrice.multiply(BigDecimal.valueOf(unitsPerCarton)), print);
        }

        /** Without the carton price given: worked out from the price of a piece and the pieces per carton. */
        public Line(UUID lineId, String sku, int quantity, BigDecimal unitPrice, BigDecimal lineTotal,
                    List<UUID> reservationIds, UUID designSnapshotId, String designChecksum, Integer shippedQuantity,
                    Integer deliveredQuantity, Integer cancelledQuantity, java.time.LocalDate requestedDeliveryDate,
                    Integer cartons, Integer unitsPerCarton, BigDecimal taxRate, BigDecimal taxAmount,
                    String designName, String previewUrl) {
            this(lineId, sku, quantity, unitPrice, lineTotal, reservationIds, designSnapshotId, designChecksum,
                    shippedQuantity, deliveredQuantity, cancelledQuantity, requestedDeliveryDate, cartons,
                    unitsPerCarton, taxRate, taxAmount, designName, previewUrl,
                    unitPrice == null || unitsPerCarton == null || cartons == null ? null
                            : unitPrice.multiply(BigDecimal.valueOf(unitsPerCarton)));
        }

        public Line(UUID lineId, String sku, int quantity, BigDecimal unitPrice, BigDecimal lineTotal,
                    List<UUID> reservationIds, UUID designSnapshotId, String designChecksum, Integer shippedQuantity,
                    Integer deliveredQuantity, Integer cancelledQuantity, java.time.LocalDate requestedDeliveryDate,
                    Integer cartons, Integer unitsPerCarton, BigDecimal taxRate, BigDecimal taxAmount) {
            this(lineId, sku, quantity, unitPrice, lineTotal, reservationIds, designSnapshotId, designChecksum,
                    shippedQuantity, deliveredQuantity, cancelledQuantity, requestedDeliveryDate, cartons,
                    unitsPerCarton, taxRate, taxAmount, null, null);
        }

        public Line(UUID lineId, String sku, int quantity, BigDecimal unitPrice, BigDecimal lineTotal,
                    List<UUID> reservationIds, UUID designSnapshotId, String designChecksum, Integer shippedQuantity,
                    Integer deliveredQuantity, Integer cancelledQuantity, java.time.LocalDate requestedDeliveryDate,
                    Integer cartons, Integer unitsPerCarton) {
            this(lineId, sku, quantity, unitPrice, lineTotal, reservationIds, designSnapshotId, designChecksum,
                    shippedQuantity, deliveredQuantity, cancelledQuantity, requestedDeliveryDate, cartons,
                    unitsPerCarton, null, null);
        }

        public Line(UUID lineId, String sku, int quantity, BigDecimal unitPrice, BigDecimal lineTotal,
                    List<UUID> reservationIds, UUID designSnapshotId, String designChecksum, Integer shippedQuantity,
                    Integer deliveredQuantity, Integer cancelledQuantity, java.time.LocalDate requestedDeliveryDate) {
            this(lineId, sku, quantity, unitPrice, lineTotal, reservationIds, designSnapshotId, designChecksum,
                    shippedQuantity, deliveredQuantity, cancelledQuantity, requestedDeliveryDate, null, null, null,
                    null);
        }

        public Line(UUID lineId, String sku, int quantity, BigDecimal unitPrice, BigDecimal lineTotal,
                    List<UUID> reservationIds, UUID designSnapshotId, String designChecksum, Integer shippedQuantity,
                    Integer deliveredQuantity, Integer cancelledQuantity) {
            this(lineId, sku, quantity, unitPrice, lineTotal, reservationIds, designSnapshotId, designChecksum,
                    shippedQuantity, deliveredQuantity, cancelledQuantity, null);
        }
    }
}
