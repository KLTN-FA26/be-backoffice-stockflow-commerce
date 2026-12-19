package com.stockflow.order.api;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;

import java.util.List;
import java.util.UUID;

/**
 * Intent: place the order an accepted quote becomes (the quote service converts it, {@code QuotedOrders}). There is no
 * cart and no checkout any more (team plan 5-2), and no other way to place an order (4B-10).
 *
 * <p>Records with compact-constructor validation, so an instance that exists is structurally
 * valid. The caller cannot hand the service a command with zero lines and discover the problem
 * three layers down.</p>
 *
 * <p>{@code pricingRequestId} (quote rework 18/12, D6): the pricing request the accepted quote was drawn from - the order
 * reads its route (warehouse, producers) from there, live; null for a quote of before. Each line names its request line
 * likewise ({@link Line#pricingRequestLineId}).</p>
 */
public record PlaceOrderCommand(
        UUID requestId,
        UUID customerId,
        UUID shippingAddressId,
        UUID billingAddressId,
        boolean snapshotCustomer,
        List<Line> lines,
        List<Fee> fees,
        AgreedAddress agreedShippingAddress,
        UUID pricingRequestId
) {

    /** From a quote that came from no pricing request. */
    public PlaceOrderCommand(UUID requestId, UUID customerId, UUID shippingAddressId, UUID billingAddressId,
                             boolean snapshotCustomer, List<Line> lines, List<Fee> fees,
                             AgreedAddress agreedShippingAddress) {
        this(requestId, customerId, shippingAddressId, billingAddressId, snapshotCustomer, lines, fees,
                agreedShippingAddress, null);
    }

    /**
     * Without an agreed address: the shipping address is {@code shippingAddressId} (a quote sent before it had an
     * address, VC-8).
     */
    public PlaceOrderCommand(UUID requestId, UUID customerId, UUID shippingAddressId, UUID billingAddressId,
                             boolean snapshotCustomer, List<Line> lines, List<Fee> fees) {
        this(requestId, customerId, shippingAddressId, billingAddressId, snapshotCustomer, lines, fees, null, null);
    }

    public PlaceOrderCommand {
        if (agreedShippingAddress != null && shippingAddressId != null) {
            throw new IllegalArgumentException("the order goes to the agreed address or to a chosen one, not both");
        }
        if (requestId == null) throw new IllegalArgumentException("requestId is required");
        if (customerId == null) throw new IllegalArgumentException("customerId is required");
        if (lines == null || lines.isEmpty()) {
            throw new IllegalArgumentException("An order needs at least one line");
        }
        lines = List.copyOf(lines);
        if (pricingRequestId == null && lines.stream().anyMatch(l -> l.pricingRequestLineId() != null)) {
            throw new IllegalArgumentException("a line names a pricing request line only on an order from that request");
        }
        fees = fees == null ? List.of() : List.copyOf(fees);
    }

    /**
     * VC-8: the delivery address the customer accepted on the quote, as the quote kept it - the order is delivered
     * there, whatever the address book says now. Required fields as the order's address snapshot needs them.
     *
     * @param geo the point the quote kept, or null
     */
    public record AgreedAddress(String recipientName, String phone, String line1, String line2, String wardCode,
                                String wardName, String provinceCode, String provinceName, String countryCode,
                                String postalCode, com.stockflow.common.domain.GeoPoint geo) {

        public AgreedAddress {
            if (recipientName == null || phone == null || line1 == null || wardCode == null || wardName == null
                    || provinceCode == null || provinceName == null || countryCode == null) {
                throw new IllegalArgumentException("an agreed address has a recipient, a phone, a street, a ward and "
                        + "a province");
            }
        }
    }

    /**
     * A fee line of the accepted quote (4B-3; kltn-docs 14 BR-09, BR-17, BR-20): its amount and the VAT rate fixed on it.
     *
     * @param sku the SKU a plate fee is for; null on the shipping fee
     */
    public record Fee(FeeKind kind, Sku sku, Money amount, java.math.BigDecimal taxRate) {

        public Fee {
            if (kind == null) throw new IllegalArgumentException("kind is required");
            if (amount == null || amount.isNegative()) throw new IllegalArgumentException("amount is not negative");
            if (taxRate == null) throw new IllegalArgumentException("taxRate is required");
            if (kind.namesSku() != (sku != null)) {
                throw new IllegalArgumentException("a plate fee and a carton surcharge name their SKU; the shipping fee "
                        + "names none");
            }
        }
    }

    /**
     * One line.
     *
     * @param designSnapshotId set only for print-on-demand items; identifies the frozen design the
     *                         customer approved, so a later edit to the design cannot change what
     *                         was ordered
     * @param requestedDeliveryDate the date the customer asked to receive a print line or a line in cartons
     *                         (SCRUM-502, from its quote). Null when none was asked; never set on a stock line
     * @param carton           how a line of the customer's own SKU was ordered (4B-2): {@code quantity} is its pieces;
     *                         null for any other line
     * @param taxRate          the VAT rate fixed on the accepted quote line (4B-3, 14 BR-21), a percentage; null for a
     *                         line without VAT
     * @param pricingRequestLineId the pricing request line the quote line priced (D6); null on a quote of before
     */
    public record Line(Sku sku, int quantity, Money unitPrice, UUID designSnapshotId,
                       java.time.LocalDate requestedDeliveryDate, Carton carton, java.math.BigDecimal taxRate,
                       UUID pricingRequestLineId) {

        /** Of a quote line that priced no pricing request line. */
        public Line(Sku sku, int quantity, Money unitPrice, UUID designSnapshotId,
                    java.time.LocalDate requestedDeliveryDate, Carton carton, java.math.BigDecimal taxRate) {
            this(sku, quantity, unitPrice, designSnapshotId, requestedDeliveryDate, carton, taxRate, null);
        }

        /** Without VAT. */
        public Line(Sku sku, int quantity, Money unitPrice, UUID designSnapshotId,
                    java.time.LocalDate requestedDeliveryDate, Carton carton) {
            this(sku, quantity, unitPrice, designSnapshotId, requestedDeliveryDate, carton, null);
        }

        /** Not ordered in cartons. */
        public Line(Sku sku, int quantity, Money unitPrice, UUID designSnapshotId,
                    java.time.LocalDate requestedDeliveryDate) {
            this(sku, quantity, unitPrice, designSnapshotId, requestedDeliveryDate, null, null);
        }

        /** Without a requested delivery date. */
        public Line(Sku sku, int quantity, Money unitPrice, UUID designSnapshotId) {
            this(sku, quantity, unitPrice, designSnapshotId, null, null, null);
        }

        public Line {
            if (sku == null) throw new IllegalArgumentException("sku is required");
            if (quantity < 1) throw new IllegalArgumentException("quantity must be at least 1");
            if (unitPrice == null) throw new IllegalArgumentException("unitPrice is required");
            if (unitPrice.isNegative()) {
                throw new IllegalArgumentException("unitPrice must not be negative");
            }
            if (requestedDeliveryDate != null && designSnapshotId == null && carton == null) {
                throw new IllegalArgumentException("only a print line or a line in cartons has a requested delivery date");
            }
            if (carton != null && (long) carton.cartons() * carton.unitsPerCarton() != quantity) {
                throw new IllegalArgumentException("quantity must be cartons x unitsPerCarton");
            }
        }
    }

    /**
     * Cartons of the customer's own SKU, as the accepted quote line fixed them (kltn-docs 14 BR-08).
     *
     * @param uomConversionId the SKU's carton unit
     * @param unitsPerCarton  pieces per carton fixed on the quote line
     * @param batchCartons    the line's cartons in each delivery batch the quote planned (VC-10); null when the quote
     *                        line had none. Kept on the order line (flow audit 2026-12-03 §6.2): a supplementary quote
     *                        rebuilds the order's shipping on it for the lines it leaves alone
     * @param shippingSurchargePerCarton the surcharge per carton accepted (VC-2); null when the quote line had none
     * @param cartonSurchargePerCarton   pricing plan 2026-12-03 section 4: the surcharge per carton accepted with its
     *                                   reason; both null when the quote line had none
     */
    public record Carton(UUID uomConversionId, int cartons, int unitsPerCarton, java.util.List<Integer> batchCartons,
                         java.math.BigDecimal shippingSurchargePerCarton, java.math.BigDecimal cartonSurchargePerCarton,
                         String cartonSurchargeReason) {

        /** Without the delivery plan and the surcharge (a quote line saved before VC-2, VC-10). */
        public Carton(UUID uomConversionId, int cartons, int unitsPerCarton) {
            this(uomConversionId, cartons, unitsPerCarton, null, null);
        }

        /** Without a surcharge per carton (pricing plan section 4). */
        public Carton(UUID uomConversionId, int cartons, int unitsPerCarton, java.util.List<Integer> batchCartons,
                      java.math.BigDecimal shippingSurchargePerCarton) {
            this(uomConversionId, cartons, unitsPerCarton, batchCartons, shippingSurchargePerCarton, null, null);
        }

        public Carton {
            if (uomConversionId == null) throw new IllegalArgumentException("uomConversionId is required");
            if (cartons < 1) throw new IllegalArgumentException("cartons must be at least 1");
            if (unitsPerCarton < 2) throw new IllegalArgumentException("a carton holds more than one piece");
            batchCartons = batchCartons == null ? null : java.util.List.copyOf(batchCartons);
            if ((cartonSurchargePerCarton == null) != (cartonSurchargeReason == null)) {
                throw new IllegalArgumentException("a surcharge per carton goes with its reason");
            }
        }
    }
}
