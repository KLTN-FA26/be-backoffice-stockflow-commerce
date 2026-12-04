package com.stockflow.order.internal.domain;

import java.math.BigDecimal;

/**
 * How far below its reference, in percent, a quote's price may be before the Sales Manager approves it (kltn-docs 14
 * BR-10, D40; pricing plan 2026-12-03 section 1, owner decision Q6). The Sales Manager keeps it on screen
 * ({@code ordering.price_approval_setting}); it used to be a configuration value nobody on the business side could
 * change. An interface so the quote's price check asks one place, read in its own transaction, and a unit test hands it a
 * constant.
 */
@FunctionalInterface
public interface PriceApprovalThreshold {

    /** The threshold in force, in [0, 100), 2 decimals. */
    BigDecimal percent();
}
