package com.stockflow.order.internal.service;

import java.math.BigDecimal;

/**
 * What a first-time SKU's plate-fee line starts from on a quote (pricing plan 2026-12-03 section 3; owner decision
 * 03/12: a default table the Sales Manager keeps, Sales may change the amount and the rate on each quote).
 *
 * <p>The key is the SKU's catalogue product, for any number of print colours (D132, open): the templates no longer say
 * how many colours a design prints in (V20270206000100 dropped max_colors; the producer chooses the inks), so no data
 * gives the colours a row could be chosen by. A row for a given number of colours is kept by the table but never
 * applied here.</p>
 */
interface PlateFeeDefaults {

    /**
     * @param amount     the default amount, whole VND excl. VAT; null when no row applies
     * @param ownTaxRate the row's own VAT percent; null when it follows the class rate (D131)
     */
    record Prefill(BigDecimal amount, BigDecimal ownTaxRate) {
    }

    /** The default of {@code sku}'s plate fee; null when no row applies. */
    Prefill prefill(String sku);
}
