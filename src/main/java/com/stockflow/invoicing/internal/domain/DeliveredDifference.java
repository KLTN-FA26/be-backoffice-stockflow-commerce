package com.stockflow.invoicing.internal.domain;

import com.stockflow.common.id.Identifiers;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * <b>What an issued invoice says was delivered, against what was</b> (kltn-docs 21 §4.4, BR-19; TT-9; delivery round
 * P6): the warehouse manager corrected the cartons a customer received after the invoice was issued, and the difference
 * is adjusted - goods line by goods line, at the unit price, unit and VAT rate of the line the invoice carries (the
 * original's), a decrease for what is no longer delivered and an increase for what is delivered now. Fee lines are not
 * touched: only the cartons changed. Pure.
 *
 * <p>"What the invoice says was delivered" is the original's goods lines and those of the adjustments of a corrected
 * delivery already issued against it ({@code DELIVERY_CORRECTED}) - not a return's nor a discount's, which are not about
 * the delivery. A line of the delivery the original does not carry (no carton of it was received when it was drawn up)
 * is added at the price and rate of the delivery as it stands, which is what the original would have carried.</p>
 */
public final class DeliveredDifference {

    /**
     * The lines of the adjustments to draw up: those that reduce and those that add, each numbered from 1 - one
     * adjustment is one way ({@code ck_einvoice_delivery_corrected}).
     */
    public record Split(List<EInvoiceLine> decrease, List<EInvoiceLine> increase) {

        public Split {
            decrease = List.copyOf(decrease);
            increase = List.copyOf(increase);
        }

        /** Whether the invoice already says what was delivered. */
        public boolean none() {
            return decrease.isEmpty() && increase.isEmpty();
        }
    }

    private DeliveredDifference() {
    }

    /**
     * @param invoiced  the goods (and other) lines the invoice and its issued corrections of the delivery carry
     * @param delivered the goods lines a draft of the delivery would carry now
     * @return the difference; empty when a line's difference is not a whole number of the unit it is invoiced in (a
     *         carton line differing by loose pieces): adjusted by hand
     */
    public static Optional<Split> of(List<EInvoiceLine> invoiced, List<EInvoiceLine> delivered) {
        Map<UUID, Long> invoicedPieces = new LinkedHashMap<>();
        Map<UUID, EInvoiceLine> template = new LinkedHashMap<>();
        for (EInvoiceLine line : invoiced) {
            if (line.kind() != EInvoiceLine.Kind.GOODS || line.orderLineId() == null) {
                continue;
            }
            invoicedPieces.merge(line.orderLineId(), line.pieces(), Long::sum);
            template.putIfAbsent(line.orderLineId(), line);
        }
        Map<UUID, Long> deliveredPieces = new LinkedHashMap<>();
        for (EInvoiceLine line : delivered) {
            if (line.kind() != EInvoiceLine.Kind.GOODS || line.orderLineId() == null) {
                continue;
            }
            deliveredPieces.merge(line.orderLineId(), line.pieces(), Long::sum);
            template.putIfAbsent(line.orderLineId(), line);
        }
        List<EInvoiceLine> decrease = new ArrayList<>();
        List<EInvoiceLine> increase = new ArrayList<>();
        for (Map.Entry<UUID, EInvoiceLine> entry : template.entrySet()) {
            long diff = deliveredPieces.getOrDefault(entry.getKey(), 0L)
                    - invoicedPieces.getOrDefault(entry.getKey(), 0L);
            if (diff == 0) {
                continue;
            }
            EInvoiceLine like = entry.getValue();
            int perUnit = like.unitsPerCarton() == null ? 1 : like.unitsPerCarton();
            if (diff % perUnit != 0) {
                return Optional.empty();
            }
            List<EInvoiceLine> into = diff < 0 ? decrease : increase;
            into.add(like.corrected(Identifiers.newId(), into.size() + 1, Math.toIntExact(diff / perUnit),
                    like.unitsPerCarton(), like.unit(), like.unitPrice(), like.taxRate(), like.itemName()));
        }
        return Optional.of(new Split(decrease, increase));
    }
}
