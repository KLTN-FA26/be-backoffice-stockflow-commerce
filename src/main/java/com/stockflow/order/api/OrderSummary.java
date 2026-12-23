package com.stockflow.order.api;

import com.stockflow.common.domain.GeoPoint;
import com.stockflow.common.domain.Money;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Read model of an order, for other modules and for the API.
 *
 * <p>Flat and immutable. Handing out the {@code Order} aggregate would let a caller invoke
 * {@code confirmPayment()} on it outside a transaction, which is exactly the kind of bypass the
 * module boundary exists to prevent.</p>
 */
public record OrderSummary(
        UUID orderId,
        String orderNumber,
        UUID customerId,
        OrderStatus status,
        Money total,
        List<LineSummary> lines,
        Instant placedAt,
        String createdBy,
        Instant lastModifiedAt,
        String lastModifiedBy,
        String contactName,
        String contactEmail,
        String contactPhone,
        AddressSummary shippingAddress,
        AddressSummary billingAddress,
        UUID warehouseId,
        Instant releasedAt,
        Cancellation cancellation,
        Lifecycle lifecycle,
        Charges charges,
        Long version
) {

    /**
     * Without the version: callers written before it (WF-05 Q-12). {@code version} is the order's optimistic-lock
     * version, which a write that guards against a concurrent change (the lost-shipment closure) sends back; null
     * where it was not read.
     */
    public OrderSummary(UUID orderId, String orderNumber, UUID customerId, OrderStatus status, Money total,
                        List<LineSummary> lines, Instant placedAt, String createdBy, Instant lastModifiedAt,
                        String lastModifiedBy, String contactName, String contactEmail, String contactPhone,
                        AddressSummary shippingAddress, AddressSummary billingAddress, UUID warehouseId,
                        Instant releasedAt, Cancellation cancellation, Lifecycle lifecycle, Charges charges) {
        this(orderId, orderNumber, customerId, status, total, lines, placedAt, createdBy, lastModifiedAt,
                lastModifiedBy, contactName, contactEmail, contactPhone, shippingAddress, billingAddress, warehouseId,
                releasedAt, cancellation, lifecycle, charges, null);
    }

    /** Without the charges block (4B-3): the total is all there is, with no VAT or fee line. */
    public OrderSummary(UUID orderId, String orderNumber, UUID customerId, OrderStatus status, Money total,
                        List<LineSummary> lines, Instant placedAt, String createdBy, Instant lastModifiedAt,
                        String lastModifiedBy, String contactName, String contactEmail, String contactPhone,
                        AddressSummary shippingAddress, AddressSummary billingAddress, UUID warehouseId,
                        Instant releasedAt, Cancellation cancellation, Lifecycle lifecycle) {
        this(orderId, orderNumber, customerId, status, total, lines, placedAt, createdBy, lastModifiedAt,
                lastModifiedBy, contactName, contactEmail, contactPhone, shippingAddress, billingAddress, warehouseId,
                releasedAt, cancellation, lifecycle, (Charges) null);
    }

    /**
     * The order's three totals and its fee lines (4B-3; kltn-docs 14 BR-09): before tax (goods and fees), the VAT, and
     * {@link #total()} with it.
     */
    public record Charges(Money netTotal, Money taxTotal, List<FeeSummary> fees) {

        /** {@code fees} null: not loaded (a list row carries the totals, not the fee lines). */
        public Charges {
            fees = fees == null ? null : List.copyOf(fees);
        }
    }

    /**
     * A fee line: the plate fee of a SKU produced for the first time, the shipping fee, or a SKU's carton surcharge;
     * its VAT. A {@code CARTON_SURCHARGE} also says what it is made of (pricing round 2 item 7): the surcharge per
     * carton, the reason the customer reads, and the cartons it is charged on - null on every other kind.
     */
    public record FeeSummary(FeeKind kind, String sku, Money amount, java.math.BigDecimal taxRate, Money taxAmount,
                             java.math.BigDecimal cartonSurchargePerCarton, String cartonSurchargeReason,
                             Integer cartons) {

        /** A fee line that is no carton surcharge. */
        public FeeSummary(FeeKind kind, String sku, Money amount, java.math.BigDecimal taxRate, Money taxAmount) {
            this(kind, sku, amount, taxRate, taxAmount, null, null, null);
        }
    }

    /** The total before tax: {@link Charges#netTotal()}, or the total of an order without charges. */
    public Money netTotal() {
        return charges == null ? total : charges.netTotal();
    }

    /** Without the lifecycle block (G3-2): callers written before it. */
    public OrderSummary(UUID orderId, String orderNumber, UUID customerId, OrderStatus status, Money total,
                        List<LineSummary> lines, Instant placedAt, String createdBy, Instant lastModifiedAt,
                        String lastModifiedBy, String contactName, String contactEmail, String contactPhone,
                        AddressSummary shippingAddress, AddressSummary billingAddress, UUID warehouseId,
                        Instant releasedAt, Cancellation cancellation) {
        this(orderId, orderNumber, customerId, status, total, lines, placedAt, createdBy, lastModifiedAt,
                lastModifiedBy, contactName, contactEmail, contactPhone, shippingAddress, billingAddress, warehouseId,
                releasedAt, cancellation, (Lifecycle) null);
    }

    /**
     * Hold, milestones, shipments and what a partly fulfilled order is worth (G3-2; split shipments, G4-Q3). Null on
     * rows that do not carry it. Since 4B-10 no money of the order's own: what it has been paid and still owes is its
     * contract's installments' ({@code GET /api/v1/installments/orders/{orderId}}).
     *
     * @param holdReason             set while ON_HOLD
     * @param statusBeforeHold       where resolving the hold goes back to; null for a credit hold
     * @param holdNote               what the coordinator wrote; staff only
     * @param packedAt               when a package of the order was first completed: from then on it is not cancelled
     * @param deliveryFailureReason  set while DELIVERY_FAILED
     * @param effectiveTotal         the total less the units closed out of a partly fulfilled order
     * @param amountDueBeforeHandover what the order knows must be paid before the goods may leave: zero since 4B-10 -
     *                               the handover reads the installments under the order's lock (15 BR-08)
     * @param allowPartialShipment   Sales allowed the order to ship in parts (PACK-PARTIAL, lead's decision
     *                               2026-10-21): packing may complete part of it and part of it may be handed over
     * @param goodsLeftAt            SCRUM-392: when goods of the order first left on a load plan's vehicle, before a
     *                               shipment of it is handed over - from then it is not cancelled (review of #162)
     * @param firstLabeledAt         4C-6: when the order's first shipping carton was labelled; no longer a lock
     *                               (owner decision LC-KHOA2-0212): kept for history
     * @param loadingStartedAt       LC-HUY / LC-SAUXEP: when the first vehicle carrying the order was handed over (before
     *                               04/12/2026: its first carton scanned onto a truck) -
     *                               from then it is not cancelled and its delivery address does not change
     */
    public record Lifecycle(HoldReason holdReason, OrderStatus statusBeforeHold, String holdNote, Instant packedAt,
                            Instant shippedAt, Instant deliveredAt, DeliveryFailureReason deliveryFailureReason, Instant completedAt,
                            Instant closedAt, BigDecimal effectiveTotal, BigDecimal amountDueBeforeHandover,
                            List<LineProgress> lines, List<Shipment> shipments,
                            boolean allowPartialShipment, Instant goodsLeftAt, Instant firstLabeledAt,
                            Instant loadingStartedAt) {

        public Lifecycle {
            lines = lines == null ? List.of() : List.copyOf(lines);
            shipments = shipments == null ? List.of() : List.copyOf(shipments);
        }

        /** Without loadingStartedAt (callers written before LC-HUY): nothing of the order handed over yet. */
        public Lifecycle(HoldReason holdReason, OrderStatus statusBeforeHold, String holdNote, Instant packedAt,
                         Instant shippedAt, Instant deliveredAt, DeliveryFailureReason deliveryFailureReason,
                         Instant completedAt, Instant closedAt, BigDecimal effectiveTotal,
                         BigDecimal amountDueBeforeHandover, List<LineProgress> lines,
                         List<Shipment> shipments, boolean allowPartialShipment, Instant goodsLeftAt,
                         Instant firstLabeledAt) {
            this(holdReason, statusBeforeHold, holdNote, packedAt, shippedAt, deliveredAt, deliveryFailureReason,
                    completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, lines, shipments,
                    allowPartialShipment, goodsLeftAt, firstLabeledAt, null);
        }

        /** Without the first label (callers written before 4C-6): no carton labelled. */
        public Lifecycle(HoldReason holdReason, OrderStatus statusBeforeHold, String holdNote, Instant packedAt,
                         Instant shippedAt, Instant deliveredAt, DeliveryFailureReason deliveryFailureReason,
                         Instant completedAt, Instant closedAt, BigDecimal effectiveTotal,
                         BigDecimal amountDueBeforeHandover, List<LineProgress> lines,
                         List<Shipment> shipments, boolean allowPartialShipment, Instant goodsLeftAt) {
            this(holdReason, statusBeforeHold, holdNote, packedAt, shippedAt, deliveredAt, deliveryFailureReason,
                    completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, lines,
                    shipments, allowPartialShipment, goodsLeftAt, null);
        }

        /**
         * The order is locked against cancellation and a change of delivery address: a carton of it is on a truck
         * (LC-HUY / LC-SAUXEP).
         */
        public boolean packedForGood() {
            return loadingStartedAt != null;
        }

        /** Without goodsLeftAt (callers written before SCRUM-392): no goods left on a vehicle yet. */
        public Lifecycle(HoldReason holdReason, OrderStatus statusBeforeHold, String holdNote, Instant packedAt,
                         Instant shippedAt, Instant deliveredAt, DeliveryFailureReason deliveryFailureReason,
                         Instant completedAt, Instant closedAt, BigDecimal effectiveTotal,
                         BigDecimal amountDueBeforeHandover, List<LineProgress> lines,
                         List<Shipment> shipments, boolean allowPartialShipment) {
            this(holdReason, statusBeforeHold, holdNote, packedAt, shippedAt, deliveredAt, deliveryFailureReason,
                    completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, lines,
                    shipments, allowPartialShipment, null);
        }

        /** Without the partial-shipment block (callers written before PACK-PARTIAL): not allowed. */
        public Lifecycle(HoldReason holdReason, OrderStatus statusBeforeHold, String holdNote, Instant packedAt,
                         Instant shippedAt, Instant deliveredAt, DeliveryFailureReason deliveryFailureReason,
                         Instant completedAt, Instant closedAt, BigDecimal effectiveTotal,
                         BigDecimal amountDueBeforeHandover, List<LineProgress> lines,
                         List<Shipment> shipments) {
            this(holdReason, statusBeforeHold, holdNote, packedAt, shippedAt, deliveredAt, deliveryFailureReason,
                    completedAt, closedAt, effectiveTotal, amountDueBeforeHandover, lines,
                    shipments, false);
        }
    }

    /**
     * How much of one line went out: in shipments not returned (a carton a make-up delivery carries again counts there
     * only), received by the customer (of a delivery with exceptions, the cartons received), and closed.
     */
    public record LineProgress(UUID lineId, int shippedQuantity, int deliveredQuantity, int cancelledQuantity) {
    }

    /** Units of one order line in one shipment. */
    public record ShipmentLine(UUID lineId, int quantity) {
    }

    /**
     * One shipment of the order, as the order knows it (from its handover). Nothing is collected on delivery
     * (kltn-docs 09 BR-08).
     *
     * @param carriage      number, parcels and carrier as fulfillment handed it over (G4-2a); null before that
     * @param unitsClosedAt WF-05 Q-7 / Q-12: when its units were closed without being delivered - its return receipt
     *                      confirmed, or closed as lost; null while they are still the shipment's
     * @param deliveryBatchId the delivery batch (Dợt) of the order this shipment leaves for; null when unknown
     */
    public record Shipment(UUID shipmentId, OrderShipmentStatus status, BigDecimal amount, Instant handedOverAt,
                           Instant outcomeAt, DeliveryFailureReason failureReason, List<ShipmentLine> lines,
                           ShipmentHandover.Carriage carriage, Instant unitsClosedAt, UUID deliveryBatchId) {

        public Shipment {
            lines = lines == null ? List.of() : List.copyOf(lines);
        }

        /** Without the delivery batch: callers written before it. */
        public Shipment(UUID shipmentId, OrderShipmentStatus status, BigDecimal amount, Instant handedOverAt,
                        Instant outcomeAt, DeliveryFailureReason failureReason, List<ShipmentLine> lines,
                        ShipmentHandover.Carriage carriage, Instant unitsClosedAt) {
            this(shipmentId, status, amount, handedOverAt, outcomeAt, failureReason, lines, carriage, unitsClosedAt,
                    null);
        }

        /** Without when its units were closed (WF-05): callers written before it. */
        public Shipment(UUID shipmentId, OrderShipmentStatus status, BigDecimal amount, Instant handedOverAt,
                        Instant outcomeAt, DeliveryFailureReason failureReason, List<ShipmentLine> lines,
                        ShipmentHandover.Carriage carriage) {
            this(shipmentId, status, amount, handedOverAt, outcomeAt, failureReason, lines, carriage, null, null);
        }

        /**
         * WF-05 F-5 (Q-12): Sales may close it as lost - it failed as LOST, or came back from the carrier with no
         * return receipt yet - and its units are still on it. The same rule {@code Order.closeLostShipment} applies.
         */
        public boolean lostClosable() {
            return unitsClosedAt == null && (status == OrderShipmentStatus.RETURNED
                    || status == OrderShipmentStatus.DELIVERY_FAILED && failureReason == DeliveryFailureReason.LOST);
        }

        /** Without the carriage (G4-2a): callers written before it. */
        public Shipment(UUID shipmentId, OrderShipmentStatus status, BigDecimal amount, Instant handedOverAt,
                        Instant outcomeAt, DeliveryFailureReason failureReason, List<ShipmentLine> lines) {
            this(shipmentId, status, amount, handedOverAt, outcomeAt, failureReason, lines, null);
        }
    }

    /** With the release block but without the cancellation: list rows of other modules. */
    public OrderSummary(UUID orderId, String orderNumber, UUID customerId, OrderStatus status, Money total,
                        List<LineSummary> lines, Instant placedAt, String createdBy, Instant lastModifiedAt,
                        String lastModifiedBy, String contactName, String contactEmail, String contactPhone,
                        AddressSummary shippingAddress, AddressSummary billingAddress, UUID warehouseId,
                        Instant releasedAt) {
        this(orderId, orderNumber, customerId, status, total, lines, placedAt, createdBy, lastModifiedAt,
                lastModifiedBy, contactName, contactEmail, contactPhone, shippingAddress, billingAddress, warehouseId,
                releasedAt, (Cancellation) null);
    }

    /** Why and on what terms a cancelled order was cancelled; null while it is not. */
    /**
     * @param retainedAmount what the order kept of money it received; 0 since 4B-10 - the fee is settled on the
     *                       installments (4B-9, {@code GET /api/v1/refunds/orders/{orderId}})
     * @param feeAmount      the amount agreed with the customer (Q2)
     * @param feeBearer      who bears the fee kept, agreed amount or share (D46, D50); null when none was kept
     */
    public record Cancellation(CancellationReasonCode reasonCode, String reason, BigDecimal retainedAmount,
                               String feeReason, String feeDetail, BigDecimal feeAmount,
                               CancellationFeeBearer feeBearer) {

        /** Without who bears the fee (D46, D50). */
        public Cancellation(CancellationReasonCode reasonCode, String reason, BigDecimal retainedAmount,
                            String feeReason, String feeDetail, BigDecimal feeAmount) {
            this(reasonCode, reason, retainedAmount, feeReason, feeDetail, feeAmount, null);
        }

        public Cancellation(CancellationReasonCode reasonCode, String reason, BigDecimal retainedAmount) {
            this(reasonCode, reason, retainedAmount, null, null, null, null);
        }
    }

    public OrderSummary(UUID orderId, String orderNumber, UUID customerId, OrderStatus status,
                        Money total, List<LineSummary> lines, Instant placedAt) {
        this(orderId, orderNumber, customerId, status, total, lines, placedAt,
                null, null, null, null, null, null, null, null);
    }

    /** Without the release block: rows and callers that do not show where an order ships from. */
    public OrderSummary(UUID orderId, String orderNumber, UUID customerId, OrderStatus status, Money total,
                        List<LineSummary> lines, Instant placedAt, String createdBy, Instant lastModifiedAt,
                        String lastModifiedBy, String contactName, String contactEmail, String contactPhone,
                        AddressSummary shippingAddress, AddressSummary billingAddress) {
        this(orderId, orderNumber, customerId, status, total, lines, placedAt, createdBy, lastModifiedAt,
                lastModifiedBy, contactName, contactEmail, contactPhone, shippingAddress, billingAddress,
                null, null);
    }

    public record AddressSummary(String recipientName, String phone, String line1, String line2,
                                 String wardCode, String wardName, String provinceCode,
                                 String provinceName, String countryCode, String postalCode,
                                 /* the address's point on the map, or null (kltn-docs 14 BR-24, 09 BR-29) */
                                 GeoPoint geo) {
        /** An address not placed on the map. */
        public AddressSummary(String recipientName, String phone, String line1, String line2, String wardCode,
                              String wardName, String provinceCode, String provinceName, String countryCode,
                              String postalCode) {
            this(recipientName, phone, line1, line2, wardCode, wardName, provinceCode, provinceName, countryCode,
                    postalCode, null);
        }
    }

    /**
     * @param reservationIds every hold inventory gave back for this line — one per lot it was drawn
     *                       from — kept so cancellation knows what to release
     * @param requestedDeliveryDate the date the customer asked to receive a print line (SCRUM-502); null when
     *                       none was asked
     * @param cartons        cartons ordered (4B-2, kltn-docs 14 BR-08): {@code quantity} is cartons x
     *                       {@code unitsPerCarton} pieces; both null for a line not ordered in cartons
     * @param taxRate        the VAT rate fixed on the line (4B-3, 14 BR-21); null with {@code taxAmount} for a line
     *                       without VAT
     */
    public record LineSummary(
            UUID lineId,
            String sku,
            int quantity,
            Money unitPrice,
            Money lineTotal,
            List<UUID> reservationIds,
            UUID designSnapshotId,
            String designChecksum,
            java.time.LocalDate requestedDeliveryDate,
            Integer cartons,
            Integer unitsPerCarton,
            java.math.BigDecimal taxRate,
            Money taxAmount
    ) {

        /** Without VAT. */
        public LineSummary(UUID lineId, String sku, int quantity, Money unitPrice, Money lineTotal,
                           List<UUID> reservationIds, UUID designSnapshotId, String designChecksum,
                           java.time.LocalDate requestedDeliveryDate, Integer cartons, Integer unitsPerCarton) {
            this(lineId, sku, quantity, unitPrice, lineTotal, reservationIds, designSnapshotId, designChecksum,
                    requestedDeliveryDate, cartons, unitsPerCarton, null, null);
        }

        /** Not ordered in cartons. */
        public LineSummary(UUID lineId, String sku, int quantity, Money unitPrice, Money lineTotal,
                           List<UUID> reservationIds, UUID designSnapshotId, String designChecksum,
                           java.time.LocalDate requestedDeliveryDate) {
            this(lineId, sku, quantity, unitPrice, lineTotal, reservationIds, designSnapshotId, designChecksum,
                    requestedDeliveryDate, null, null);
        }

        public LineSummary(UUID lineId, String sku, int quantity, Money unitPrice,
                           Money lineTotal, List<UUID> reservationIds) {
            this(lineId, sku, quantity, unitPrice, lineTotal, reservationIds, null, null, null, null, null);
        }

        /** Without a requested delivery date (SCRUM-502). */
        public LineSummary(UUID lineId, String sku, int quantity, Money unitPrice, Money lineTotal,
                           List<UUID> reservationIds, UUID designSnapshotId, String designChecksum) {
            this(lineId, sku, quantity, unitPrice, lineTotal, reservationIds, designSnapshotId, designChecksum, null,
                    null, null);
        }

        public LineSummary {
            reservationIds = reservationIds == null ? List.of() : List.copyOf(reservationIds);
        }
    }
}
