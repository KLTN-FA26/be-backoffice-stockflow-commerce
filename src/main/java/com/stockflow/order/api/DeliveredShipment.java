package com.stockflow.order.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * What a delivered shipment is invoiced for (WF-05 E2; kltn-docs 21 §4.1; NĐ 254 Điều 9 khoản 3: every delivery is
 * invoiced): the goods it carried at the contract's prices, the order's fee lines whole, and how many pieces the order
 * still means to deliver. Prices and fees are the order's, fixed when it was placed (14 BR-06); the VAT rate is the one
 * in force on the day of delivery.
 *
 * <p>Which delivery is the order's "first", and how much of a fee earlier invoices carry, is not said here: the order
 * knows when the carrier says each shipment arrived, not in which order the deliveries were recorded and invoiced, and
 * a carrier's report of an earlier time can be recorded later. The invoicing module decides that from the invoices it
 * has drawn up.</p>
 *
 * @param contractNumber        the order's live sales contract; null for an order without one
 * @param deliveryBatchId       the delivery batch it carried; null for an order without a delivery schedule
 * @param deliveredAt           when the carrier reported the delivery: the invoice's date (21 §4.1)
 * @param orderUnits            the pieces the order means to deliver as it stands now: its lines less what was
 *                              closed. It shrinks when part of the order is closed
 * @param unitsInShipment       the pieces this shipment carried
 * @param orderGoodsValue       what the goods the order means to deliver as it stands now are worth before tax - its
 *                              lines less what was closed, at their prices: what the shipping fee is shared out by
 *                              (WF-05 Q-19: by value, as payment waives it). Null from a caller that does not say
 * @param shippingFeeWaiver     the part of the shipping fee waived for shipments that ended undelivered (Q-19)
 * @param addressChangeFees     the shipping surcharges agreed for changes of the delivery address after signing
 *                              (HOP-DONG-API-2 §C3.2), oldest first, whole: the invoice decides which original carries
 *                              them. Empty for an order with none, and for a CANCELLED order
 * @param redeliveryFees        WF-05 redelivery spec PR 2 (21 BR-16): the redelivery fees this shipment carries - it
 *                              is the shipment that carried again the goods of those delivery failure cases, and their
 *                              fee item was opened. Each goes on this shipment's original, once, keyed by its case
 */
public record DeliveredShipment(UUID orderId, String orderNumber, UUID customerId, String contractNumber,
                                UUID shipmentId, String shipmentCode, UUID deliveryBatchId, Instant deliveredAt,
                                String currency, List<Line> lines, List<Fee> fees, long orderUnits,
                                long unitsInShipment, BigDecimal orderGoodsValue, ShippingFeeWaiver shippingFeeWaiver,
                                List<AddressChangeFee> addressChangeFees, List<RedeliveryFee> redeliveryFees,
                                ShippingBasis shippingBasis) {

    public DeliveredShipment {
        lines = List.copyOf(lines);
        fees = List.copyOf(fees);
        shippingFeeWaiver = shippingFeeWaiver == null ? ShippingFeeWaiver.NONE : shippingFeeWaiver;
        addressChangeFees = addressChangeFees == null ? List.of() : List.copyOf(addressChangeFees);
        redeliveryFees = redeliveryFees == null ? List.of() : List.copyOf(redeliveryFees);
    }

    /** Without a shipping basis: the fee is shared by goods value. */
    public DeliveredShipment(UUID orderId, String orderNumber, UUID customerId, String contractNumber,
                             UUID shipmentId, String shipmentCode, UUID deliveryBatchId, Instant deliveredAt,
                             String currency, List<Line> lines, List<Fee> fees, long orderUnits,
                             long unitsInShipment, BigDecimal orderGoodsValue, ShippingFeeWaiver shippingFeeWaiver,
                             List<AddressChangeFee> addressChangeFees, List<RedeliveryFee> redeliveryFees) {
        this(orderId, orderNumber, customerId, contractNumber, shipmentId, shipmentCode, deliveryBatchId, deliveredAt,
                currency, lines, fees, orderUnits, unitsInShipment, orderGoodsValue, shippingFeeWaiver,
                addressChangeFees, redeliveryFees, null);
    }

    /**
     * Pricing round 2 item 11: what the shipping fee is shared by when the order's lines carry their shipping
     * surcharges per carton (the fee is their sum): each piece's share of its line's surcharge, so a delivery's invoice
     * carries the fee its own cartons were charged - the batch's figure the quote showed - not a share of goods value.
     *
     * @param order        what the order's lines still meant to deliver are charged, surcharge x cartons not closed
     * @param perUnitByLine per order line, its surcharge per carton over its pieces per carton
     */
    public record ShippingBasis(BigDecimal order, java.util.Map<UUID, BigDecimal> perUnitByLine) {

        public ShippingBasis {
            perUnitByLine = java.util.Map.copyOf(perUnitByLine);
        }

        /** What {@code units} pieces of each line come to. */
        public BigDecimal of(java.util.Map<UUID, ? extends Number> units) {
            BigDecimal sum = BigDecimal.ZERO;
            for (java.util.Map.Entry<UUID, ? extends Number> e : units.entrySet()) {
                BigDecimal perUnit = perUnitByLine.get(e.getKey());
                if (perUnit != null && e.getValue() != null) {
                    sum = sum.add(perUnit.multiply(BigDecimal.valueOf(e.getValue().longValue())));
                }
            }
            return sum;
        }
    }

    /** Without redelivery fees. */
    public DeliveredShipment(UUID orderId, String orderNumber, UUID customerId, String contractNumber,
                             UUID shipmentId, String shipmentCode, UUID deliveryBatchId, Instant deliveredAt,
                             String currency, List<Line> lines, List<Fee> fees, long orderUnits,
                             long unitsInShipment, BigDecimal orderGoodsValue, ShippingFeeWaiver shippingFeeWaiver,
                             List<AddressChangeFee> addressChangeFees) {
        this(orderId, orderNumber, customerId, contractNumber, shipmentId, shipmentCode, deliveryBatchId, deliveredAt,
                currency, lines, fees, orderUnits, unitsInShipment, orderGoodsValue, shippingFeeWaiver,
                addressChangeFees, List.of());
    }

    /**
     * The redelivery fee of one delivery failure case (WF-05 redelivery spec PR 2; 21 BR-16): the price of the trip that
     * carried its goods again, a charge for carriage of the STANDARD class, invoiced on a line of its own at the rate
     * fixed at Sales' decision - the VAT its fee item collected - on the original of the shipment that made the trip,
     * or, when that trip never arrived (it came back again, or was lost), on the order's next goods invoice drawn after
     * it (owner 2026-12-01, like an address-change surcharge's "first invoice after the change") - and on the fee-rest
     * invoice only when no delivery follows. Once, by case.
     *
     * @param caseId          the case: what makes the line once (never its amount: two cases may cost the same)
     * @param amount          the fee before VAT, whole VND, &gt; 0
     * @param taxRate         the STANDARD rate of the delivery day
     * @param contractTaxRate the rate fixed on the case: a different {@code taxRate} is flagged, never recomputed (D34)
     * @param tripCode        the carrier's code of the shipment that made the trip, which the line names; null when it
     *                        has none
     * @param decisionId      P8: the decision of a GT case (P7a) whose fee this is - each decision to deliver again has
     *                        its own fee item; null for a case decided before (D58), one fee per case
     */
    public record RedeliveryFee(UUID caseId, BigDecimal amount, BigDecimal taxRate, BigDecimal contractTaxRate,
                                String tripCode, UUID decisionId) {

        /** Without the trip's code. */
        public RedeliveryFee(UUID caseId, BigDecimal amount, BigDecimal taxRate, BigDecimal contractTaxRate) {
            this(caseId, amount, taxRate, contractTaxRate, null, null);
        }

        /** A fee of a case decided before P7a (D58): one per case, no decision. */
        public RedeliveryFee(UUID caseId, BigDecimal amount, BigDecimal taxRate, BigDecimal contractTaxRate,
                             String tripCode) {
            this(caseId, amount, taxRate, contractTaxRate, tripCode, null);
        }

        /**
         * What makes the line once (P8; 15 BR-35, 21 BR-16, GT-30): a GT case's every decision to deliver again carries a
         * fee of its own - its decision is the key; a case decided before P7a had one fee - its case is.
         */
        public UUID key() {
            return decisionId != null ? decisionId : caseId;
        }
    }

    /** Without address-change surcharges. */
    public DeliveredShipment(UUID orderId, String orderNumber, UUID customerId, String contractNumber,
                             UUID shipmentId, String shipmentCode, UUID deliveryBatchId, Instant deliveredAt,
                             String currency, List<Line> lines, List<Fee> fees, long orderUnits,
                             long unitsInShipment, BigDecimal orderGoodsValue, ShippingFeeWaiver shippingFeeWaiver) {
        this(orderId, orderNumber, customerId, contractNumber, shipmentId, shipmentCode, deliveryBatchId, deliveredAt,
                currency, lines, fees, orderUnits, unitsInShipment, orderGoodsValue, shippingFeeWaiver, List.of());
    }

    /** As before the fee was shared by value: no goods value said, nothing waived. */
    public DeliveredShipment(UUID orderId, String orderNumber, UUID customerId, String contractNumber,
                             UUID shipmentId, String shipmentCode, UUID deliveryBatchId, Instant deliveredAt,
                             String currency, List<Line> lines, List<Fee> fees, long orderUnits,
                             long unitsInShipment) {
        this(orderId, orderNumber, customerId, contractNumber, shipmentId, shipmentCode, deliveryBatchId, deliveredAt,
                currency, lines, fees, orderUnits, unitsInShipment, null, ShippingFeeWaiver.NONE);
    }

    /** What this shipment's goods are worth before tax: each line's pieces at the order's price of one. */
    public BigDecimal goodsValue() {
        return lines.stream().map(line -> line.unitPrice().multiply(BigDecimal.valueOf(line.units())))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * The goods of one order line in the shipment.
     *
     * @param name            the SKU's product name
     * @param cartons         cartons delivered; null for a line not ordered in cartons, which is counted in pieces
     * @param unitsPerCarton  pieces in a carton; null with {@code cartons}
     * @param units           pieces delivered
     * @param unitPrice       the contract's price of one piece
     * @param taxRate         the VAT rate of the SKU's tax class on the day of delivery, a percentage; for a SKU whose
     *                        product has no tax class, the highest rate, 10% (Luật Thuế GTGT 48/2024/QH15 Điều 9
     *                        khoản 4; WF-05 Q-21), flagged by {@code taxClassUnknown}; for a class with no rate that
     *                        day, the rate the order fixed, and where the order fixed none either, the day's STANDARD
     *                        rate - a guess the invoice must flag, never 0%
     * @param contractTaxRate the rate fixed on the order line; null for a line placed without VAT, which the invoice
     *                        flags: the customer never agreed to a rate
     */
    public record Line(UUID orderLineId, String sku, String name, Integer cartons, Integer unitsPerCarton, int units,
                       BigDecimal unitPrice, BigDecimal taxRate, BigDecimal contractTaxRate,
                       boolean taxClassUnknown) {

        /** A line whose product's tax class is known. */
        public Line(UUID orderLineId, String sku, String name, Integer cartons, Integer unitsPerCarton, int units,
                    BigDecimal unitPrice, BigDecimal taxRate, BigDecimal contractTaxRate) {
            this(orderLineId, sku, name, cartons, unitsPerCarton, units, unitPrice, taxRate, contractTaxRate, false);
        }
    }

    /**
     * A shipping surcharge agreed for a change of the delivery address after signing (HOP-DONG-API-2 §C3.2): a charge
     * for carriage, so of the STANDARD class, invoiced on a line of its own at the rate fixed on the change - the VAT
     * its fee item collected - and carried whole, once, by one original, as a plate fee is.
     *
     * @param amount          the surcharge before VAT, whole VND, &gt; 0
     * @param taxRate         the STANDARD rate of the day asked about (the delivery's, or the rest invoice's)
     * @param contractTaxRate the rate fixed on the change: a different {@code taxRate} is flagged, never recomputed
     *                        (D34)
     */
    public record AddressChangeFee(UUID addressChangeId, java.time.LocalDate changedOn, BigDecimal amount,
                                   BigDecimal taxRate, BigDecimal contractTaxRate) {
    }

    /**
     * A fee line of the order, whole: the invoice decides how much of it this delivery carries.
     *
     * @param sku     the SKU a plate fee is for; null on the shipping fee
     * @param taxRate the VAT rate on the day of delivery; {@code contractTaxRate} the one fixed on the order
     * @param reason  a carton surcharge's reason, which its invoice line names (pricing round 2 item 7); null on
     *                every other kind
     */
    public record Fee(FeeKind kind, String sku, BigDecimal amount, BigDecimal taxRate, BigDecimal contractTaxRate,
                      boolean taxClassUnknown, String reason) {

        /** A fee with no reason of its own. */
        public Fee(FeeKind kind, String sku, BigDecimal amount, BigDecimal taxRate, BigDecimal contractTaxRate,
                   boolean taxClassUnknown) {
            this(kind, sku, amount, taxRate, contractTaxRate, taxClassUnknown, null);
        }

        /** A fee whose tax class is known (the shipping fee's is always STANDARD). */
        public Fee(FeeKind kind, String sku, BigDecimal amount, BigDecimal taxRate, BigDecimal contractTaxRate) {
            this(kind, sku, amount, taxRate, contractTaxRate, false);
        }
    }
}
