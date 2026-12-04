package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.Sku;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * An order line a supplementary quote removes (flow audit 2026-12-03 §6), as it was when the supplement was drawn up: the
 * customer reads what goes, and the order loses it when the supplement is accepted. {@code ck_quote_line_removal_values}
 * says the same of the row.
 *
 * @param orderLineId     the order line removed; null once that line is gone (the row keeps what it was)
 * @param cartonsBefore   its cartons then
 * @param unitPriceBefore its price of one piece then
 */
public record QuoteLineRemoval(UUID id, UUID orderLineId, Sku sku, int cartonsBefore, BigDecimal unitPriceBefore) {

    public QuoteLineRemoval {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(sku, "sku");
        Objects.requireNonNull(unitPriceBefore, "unitPriceBefore");
        if (cartonsBefore < 1 || unitPriceBefore.signum() < 0) {
            throw new IllegalArgumentException("A removed line had cartons and a price");
        }
    }
}
