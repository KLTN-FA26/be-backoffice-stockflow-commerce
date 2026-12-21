package com.stockflow.order.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.order.api.CancellationReasonCode;
import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.api.OrderShipmentStatus;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The customer's own view of their orders (SCRUM-245/264, kltn-docs 17 §2-§3): a list of cards with
 * one unified status, and one order's detail with a timeline, the production state of each line and
 * where the delivery stands.
 *
 * <p>Not on {@code order :: api}: only this module's controller drives it. Nothing here exposes what
 * is internal to the shop — no actors, no hold notes, no stock reservations, no free-text reasons.
 * After handover nothing is tracked beyond what staff recorded (kltn-docs 09 BR-02): the delivery state comes
 * from the order's status and the outcomes staff recorded per shipment (BR-05).</p>
 *
 * <p>A customer sees only their own orders; someone else's order answers NOT_FOUND exactly as an
 * unknown one does (kltn-docs 18).</p>
 */
public interface CustomerOrders {

    /**
     * The status a customer reads, folded from the order status: several internal statuses are one
     * step to the customer.
     */
    enum StatusGroup {
        /** 4B-5 (17 §5.2 "Chờ ký hợp đồng"): the contract was sent and waits to be signed. */
        AWAITING_CONTRACT,
        /**
         * Audit C1 ("Hợp đồng đang được cập nhật"): the contract the customer was sent is being redrawn - they asked for
         * changes, or a supplementary quote was applied - so the order is a DRAFT again until the next revision is sent.
         */
        CONTRACT_UPDATING,
        AWAITING_PAYMENT, UNDER_REVIEW, CONFIRMED,
        /** 4A-6 (17 §5.2 "Đang chờ hàng"): AWAITING_STOCK - its goods are being produced to be received into stock. */
        AWAITING_STOCK,
        /** Legacy: an order released with lines printed in house; no order enters IN_PRODUCTION any more. */
        IN_PRODUCTION,
        PREPARING, SHIPPING, DELIVERED,
        /**
         * RETURN_REQUESTED ("Đang yêu cầu trả hàng"): a return of the delivered goods is being decided. Apart from
         * RETURNED so the customer is not told goods came back that are still with them.
         */
        RETURN_REQUESTED,
        CANCELLED,
        /**
         * The order ended in a return (RETURNED, REFUNDED, PARTIALLY_REFUNDED, or CLOSED without completing) and nothing
         * of it stayed with the customer: no shipment delivered, or every delivered unit received back.
         */
        RETURNED,
        /**
         * BE-35 (contract F-2): the order ended in a return as {@link #RETURNED} does, but the customer kept goods - a
         * delivered shipment while the carrier brought another back, or a return of part of what was delivered. Apart
         * from RETURNED so the customer is not told goods came back that are still with them.
         */
        PARTIALLY_RETURNED
    }

    /**
     * Where the parcels are, as far as staff have recorded it. With several shipments (G4-Q3) it sums them up
     * (kltn-docs 09 BR-05): PARTIALLY_DELIVERED once one arrived while another has not. {@code PARTIALLY_RETURNED}
     * (BE-35): the order ended in a return and the customer kept goods, as {@link StatusGroup#PARTIALLY_RETURNED} -
     * RETURNED would say the goods they hold came back.
     */
    enum DeliveryState {
        NOT_SHIPPED, IN_TRANSIT, PARTIALLY_DELIVERED, DELIVERY_FAILED, DELIVERED, RETURNED, PARTIALLY_RETURNED
    }

    /**
     * What the customer may do with the order now, so the portal does not keep its own copy of the rules (G3-2):
     * cancel at once, or ask for a cancellation. Ordering the same again is not among them: it opens a chat with Sales
     * on any order (kltn-docs 13 BR-08), and there is nothing to decide here.
     */
    record AllowedActions(boolean cancel, boolean requestCancellation) {
    }

    /** Where printing a line stands. {@code NOT_REQUIRED} for a line of stock goods. */
    enum ProductionState { NOT_REQUIRED, NOT_STARTED, DONE, CANCELLED }

    /**
     * @param statuses  empty or null for every status
     * @param search    part of the order number, or of the recipient's name or phone
     * @param placedFrom inclusive, a Saigon day; null for no lower bound
     * @param placedTo  inclusive, a Saigon day; null for no upper bound
     * @param sort      {@code field,direction}; {@code placedAt}, {@code orderNumber} or {@code totalAmount}
     */
    record Query(int page, int size, List<OrderStatus> statuses, String search, LocalDate placedFrom,
                 LocalDate placedTo, String sort) {
    }

    /** One row of the list. */
    /**
     * @param cancellationRequestStatus the status of the customer's latest cancellation request (PENDING, APPROVED
     *                                  or REJECTED); null when they never asked
     * @param firstItemName             what the first line is, as a quote row names its first item: the design the
     *                                  line's SKU was made to, else "product (variant)" (G3), else the SKU; null
     *                                  for an order with no line. A card
     *                                  with only a line count told the customer's orders apart by number alone
     */
    record Card(UUID orderId, String orderNumber, OrderStatus status, StatusGroup statusGroup, BigDecimal total,
                String currency, Instant placedAt, int lineCount, DeliveryState deliveryState,
                String cancellationRequestStatus, String firstItemName, String contractStatus,
                int installmentsPaid, int installmentsTotal, LocalDate nextDueDate, BigDecimal nextDueAmount) {

        public Card(UUID orderId, String orderNumber, OrderStatus status, StatusGroup statusGroup, BigDecimal total,
                    String currency, Instant placedAt, int lineCount, DeliveryState deliveryState,
                    String cancellationRequestStatus, String firstItemName) {
            this(orderId, orderNumber, status, statusGroup, total, currency, placedAt, lineCount, deliveryState,
                    cancellationRequestStatus, firstItemName, null, 0, 0, null, null);
        }

        public Card(UUID orderId, String orderNumber, OrderStatus status, StatusGroup statusGroup, BigDecimal total,
                    String currency, Instant placedAt, int lineCount, DeliveryState deliveryState,
                    String cancellationRequestStatus) {
            this(orderId, orderNumber, status, statusGroup, total, currency, placedAt, lineCount, deliveryState,
                    cancellationRequestStatus, null);
        }
    }

    /**
     * The customer's latest cancellation request of the order and how it was decided, so the portal remembers it
     * across reloads and shows a rejection. {@code note} is what the customer wrote; {@code decisionNote} what Sales
     * answered. Who decided is the shop's and is not shown.
     */
    record CancellationRequestView(String status, CancellationReasonCode reasonCode, String note, Instant requestedAt,
                                   Instant decidedAt, String decisionNote) {
    }

    /** @param goodQuantity the line's units once released (printed outside the system, in stock); 0 before */
    record Production(ProductionState state, int goodQuantity) {
    }

    /**
     * @param taxRate     the line's VAT rate (4B-3); null, with {@code taxAmount}, on a line placed without VAT
     * @param productName the name of the product the SKU belongs to; null for a SKU the product module does not know
     * @param variantName the SKU's own (variant) name; null for an unknown SKU
     */
    record Line(UUID lineId, String sku, int quantity, BigDecimal unitPrice, BigDecimal lineTotal,
                UUID designSnapshotId, Production production, Integer cartons, Integer unitsPerCarton,
                BigDecimal taxRate, BigDecimal taxAmount, String productName, String variantName) {

        /** Without the SKU's names. */
        public Line(UUID lineId, String sku, int quantity, BigDecimal unitPrice, BigDecimal lineTotal,
                    UUID designSnapshotId, Production production, Integer cartons, Integer unitsPerCarton,
                    BigDecimal taxRate, BigDecimal taxAmount) {
            this(lineId, sku, quantity, unitPrice, lineTotal, designSnapshotId, production, cartons, unitsPerCarton,
                    taxRate, taxAmount, null, null);
        }
    }

    /**
     * The order's money as its documents show it (4B-3; kltn-docs 14 BR-09, BR-21): before tax - the lines and the fee
     * lines - the VAT, and the total with it ({@link Detail#total()}).
     */
    record Charges(BigDecimal netTotal, BigDecimal taxTotal, List<Fee> fees) {

        public Charges {
            fees = fees == null ? List.of() : List.copyOf(fees);
        }
    }

    /** A plate fee (with the SKU it is for) or the shipping fee, with its VAT. */
    record Fee(String kind, String sku, BigDecimal amount, BigDecimal taxRate, BigDecimal taxAmount,
               BigDecimal cartonSurchargePerCarton, String cartonSurchargeReason, Integer cartons) {

        Fee(String kind, String sku, BigDecimal amount, BigDecimal taxRate, BigDecimal taxAmount) {
            this(kind, sku, amount, taxRate, taxAmount, null, null, null);
        }
    }

    /**
     * One step the order went through. {@code reasonCode} is set only on the cancellation step; the
     * free-text reason staff or the customer wrote is never exposed.
     */
    record TimelineEntry(OrderStatus status, StatusGroup statusGroup, Instant occurredAt,
                         CancellationReasonCode reasonCode) {
    }

    /**
     * One shipment of the order as the customer reads it (G4-2a, kltn-docs 09 BR-05): from its handover to the carrier
     * on. Who handed it over or recorded its outcome, the note on a failure, the money it carries: none of it is here.
     *
     * @param shipmentId    the shipment a return is opened against (WF-05 TH-1): an order delivered in several needs it
     *                      named ({@code RETURN_SHIPMENT_REQUIRED}), and this is where the customer reads it. Null for
     *                      the one shipment made up from the order's milestones, which a return needs no id for
     * @param shipmentCode  null for a shipment recorded before G4-2a (as is packageCount 0)
     * @param failureReason set once a delivery failed (kept after a retry delivered it, as the history does)
     * @param lines         what the shipment carried, line by line, and what of it a return may still claim
     */
    record Shipment(UUID shipmentId, String shipmentCode, OrderShipmentStatus status,
                    int packageCount,
                    Instant handedOverAt, Instant outcomeAt,
                    DeliveryFailureReason failureReason, List<ShipmentLine> lines) {

        public Shipment {
            lines = lines == null ? List.of() : List.copyOf(lines);
        }
    }

    /**
     * One order line of one shipment (WF-05 TH-1): the units the shipment carried, and how many of them a return the
     * customer opens on the portal now against that shipment may claim - from the rule opening the return applies
     * ({@code ReturnRequest.claimable}), so the portal bounds its form by it instead of keeping a copy.
     *
     * @param returnableQuantity 0 when none can be claimed now: not delivered, the window closed, a return of the line
     *                           already open on the shipment, or every unit claimed by other returns
     */
    record ShipmentLine(UUID orderLineId, String sku, int quantity, int returnableQuantity) {
    }

    /**
     * @param holdReasonPublic null unless the order is ON_HOLD: {@code AWAITING_CREDIT_APPROVAL},
     *                         {@code AWAITING_DELIVERY_DECISION} (goods of a failed delivery wait for the customer's
     *                         choice, redelivery spec §5.5) or
     *                         {@code UNDER_REVIEW}, never the internal reason
     * @param timeline         oldest first
     * @param shipments        handed over to a carrier, oldest first; empty before the first handover
     * @param shippingAddressChangedAt HOP-DONG-API-2 AC: when the delivery address last changed after the contract was
     *                         signed - the change the contract's appendix states; null when it never did
     *
     * <p>No payment block since 4B-10: the order has no payment terms or money of its own - the customer reads its
     * contract's installments ({@code GET /api/v1/installments/me/orders/{orderId}}).</p>
     */
    record Detail(UUID orderId, String orderNumber, OrderStatus status, StatusGroup statusGroup,
                  String holdReasonPublic, BigDecimal total, String currency,
                  Instant placedAt, OrderSummary.AddressSummary shippingAddress, List<Line> lines,
                  List<TimelineEntry> timeline, DeliveryState deliveryState, AllowedActions allowedActions,
                  CancellationRequestView cancellationRequest, List<Shipment> shipments, Charges charges,
                  Instant shippingAddressChangedAt, List<DeliveryFailure> deliveryFailures) {

        public Detail {
            shipments = shipments == null ? List.of() : List.copyOf(shipments);
            deliveryFailures = deliveryFailures == null ? List.of() : List.copyOf(deliveryFailures);
        }

        /** Without delivery failures. */
        public Detail(UUID orderId, String orderNumber, OrderStatus status, StatusGroup statusGroup,
                      String holdReasonPublic, BigDecimal total, String currency,
                      Instant placedAt, OrderSummary.AddressSummary shippingAddress, List<Line> lines,
                      List<TimelineEntry> timeline, DeliveryState deliveryState, AllowedActions allowedActions,
                      CancellationRequestView cancellationRequest, List<Shipment> shipments, Charges charges,
                      Instant shippingAddressChangedAt) {
            this(orderId, orderNumber, status, statusGroup, holdReasonPublic, total, currency, placedAt,
                    shippingAddress, lines, timeline, deliveryState, allowedActions, cancellationRequest, shipments,
                    charges, shippingAddressChangedAt, null);
        }

        /** Without an address change after signing. */
        public Detail(UUID orderId, String orderNumber, OrderStatus status, StatusGroup statusGroup,
                      String holdReasonPublic, BigDecimal total, String currency,
                      Instant placedAt, OrderSummary.AddressSummary shippingAddress, List<Line> lines,
                      List<TimelineEntry> timeline, DeliveryState deliveryState, AllowedActions allowedActions,
                      CancellationRequestView cancellationRequest, List<Shipment> shipments, Charges charges) {
            this(orderId, orderNumber, status, statusGroup, holdReasonPublic, total, currency, placedAt,
                    shippingAddress, lines, timeline, deliveryState, allowedActions, cancellationRequest, shipments,
                    charges, null, null);
        }
    }

    /**
     * A shipment of the order that came back, as the customer reads it (WF-05 redelivery spec §5.5): what it waits for
     * and until when - never the internal note, the staff, or the cause Sales recorded.
     *
     * @param state         {@code AWAITING_DECISION} (the customer is asked to choose before {@code decisionDueAt}),
     *                      {@code REDELIVERY_SCHEDULED}, {@code REDELIVERED}, {@code CANCELLED} (terminated) or
     *                      {@code RETURNED} (settled as the carrier's at the receipt; review A5)
     * @param decisionDueAt when the customer's answer period ends; null unless {@code AWAITING_DECISION}
     * @param redeliveryMode {@code OWN_TRIP} or {@code WITH_NEXT_BATCH} once Sales decided to deliver again; else null
     * @param travelsWithBatchSeq the batch the goods ride with ({@code WITH_NEXT_BATCH}); null otherwise
     * @param redeliveryFeeNet the redelivery fee owed, before VAT; null while none is - on a GT case until the
     *                         Accountant entered one above 0, and once Sales' withdrawal cancelled it
     * @param redeliveryFeeTax its VAT, at the rate fixed at the decision
     * @param redeliveryShipmentId the shipment that carried the goods again, once handed over
     */
    record DeliveryFailure(UUID shipmentId, String state, Instant decisionDueAt, String redeliveryMode,
                           Integer travelsWithBatchSeq, java.math.BigDecimal redeliveryFeeNet,
                           java.math.BigDecimal redeliveryFeeTax, UUID redeliveryShipmentId, String shipmentCode,
                           Integer deliveryBatchSeq, String decision, java.time.LocalDate replyDueOn) {

        /** Before a redelivery is decided. */
        DeliveryFailure(UUID shipmentId, String state, Instant decisionDueAt) {
            this(shipmentId, state, decisionDueAt, null, null, null, null, null, null, null, null, null);
        }
    }

    /**
     * The customer's orders, newest first unless {@code query.sort} says otherwise.
     *
     * @param customerId the customer profile id, resolved by the controller from the sign-in; never
     *                   from a request parameter
     * @throws com.stockflow.common.error.BusinessException 400 for an unknown sort field or a
     *         {@code placedTo} before {@code placedFrom}
     */
    PageResponse<Card> myOrders(UUID customerId, Query query);

    /**
     * One of the customer's own orders.
     *
     * @throws com.stockflow.common.error.BusinessException NOT_FOUND when the order does not exist or is
     *         not this customer's (do not reveal which)
     */
    Detail myOrder(UUID customerId, UUID orderId);
}
