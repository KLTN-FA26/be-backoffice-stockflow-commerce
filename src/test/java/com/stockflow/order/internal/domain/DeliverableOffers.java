package com.stockflow.order.internal.domain;

import com.stockflow.order.api.FeeKind;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * What an offer needs since the shipping fee plan of 2026-12-01 to be sent (and an accepted one converted), for the
 * tests that are about something else: a delivery address (VC-7), an origin warehouse (VC-9), each carton line's
 * cartons per batch (VC-10) and its surcharge (VC-2). The tests of those rules build their offers themselves.
 */
public final class DeliverableOffers {

    /** The customer's book entry the address was taken from. */
    public static final UUID ADDRESS_ID = UUID.fromString("018f0000-0000-7000-8000-00000000a001");
    public static final UUID WAREHOUSE_ID = UUID.fromString("018f0000-0000-7000-8000-00000000b001");

    private DeliverableOffers() {
    }

    public static QuoteDeliveryAddress address() {
        return new QuoteDeliveryAddress(ADDRESS_ID, "Nguyen Van A", "0901234567", "12 Le Loi", null, "26734",
                "Phuong Ben Nghe", "79", "Thanh pho Ho Chi Minh", "VN", null, null);
    }

    /**
     * {@code offer} delivered: the address and the warehouse, its batches (1 when it had none) evenly split on every
     * carton line, and a surcharge of 0 on each - unless the offer carries a typed shipping fee, which keeps the lines
     * without one (a draft of the old form, O-13). A legacy offer is returned as it is.
     */
    public static Quote.Offer of(Quote.Offer offer) {
        if (offer.legacy()) {
            return offer;
        }
        int batches = offer.plannedDeliveryBatches() == null ? 1 : offer.plannedDeliveryBatches();
        boolean typedFee = offer.fees().stream().anyMatch(fee -> fee.kind() == FeeKind.SHIPPING_FEE);
        List<QuoteLine> lines = new ArrayList<>();
        for (QuoteLine line : offer.lines()) {
            lines.add(QuoteLine.carton(line.id(), line.lineNo(), line.sku(), line.uomConversionId(),
                    line.unitsPerCarton(), line.quantity(), line.tiers(), line.acceptedQuantity(),
                    line.acceptedUnitPrice(), line.taxClass(), line.taxRate(),
                    DeliveryBatchSplit.even(line.quantity(), batches), typedFee ? null : BigDecimal.ZERO, null));
        }
        QuoteDeliveryAddress address = address();
        return new Quote.Offer(offer.validUntil(), offer.terms(), offer.requestedDeliveryDate(), lines, offer.fees(),
                batches, address.provinceCode(), address.provinceName(), address, WAREHOUSE_ID);
    }
}
