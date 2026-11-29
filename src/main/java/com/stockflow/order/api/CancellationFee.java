package com.stockflow.order.api;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * The amount Sales agreed with the customer to keep when an order is cancelled after its printing started
 * (decision Q2, 2026-10-12; BR-PRD-10, kltn-docs 17 §4.4). Entered, never computed: there is no formula. It is
 * kept out of what the customer paid — the rest is asked back as a refund by {@code payment} (Q6b) — and what
 * the payments do not cover becomes a receivable (Q6a). Recording it collects nothing and marks nothing paid. What
 * the printing cost the business is between it and its producer. Since D50 Sales may record instead that the company
 * bears the agreed amount ({@link #bearer}): kept as the company's cost, nothing of it asked of the customer.
 *
 * @param amount in whole units of the order's currency; the money received pays it first, the rest of that
 *               money is refunded (Q6b), a shortfall is owed (Q6a) - when the customer bears it
 * @param reason why the customer pays it
 * @param detail what was agreed, with whom, how it was counted
 * @param bearer who bears it (D46, D50): the customer, as above, or the company - its cost then, kept with its reason
 *               and detail, and the customer pays nothing (HOP-DONG-API-2 §C7). The HTTP layer requires it with no
 *               default; null is read as the customer, as every fee was before it was recorded
 */
public record CancellationFee(BigDecimal amount, String reason, String detail, FeeBearer bearer) {

    /** A fee the customer bears: the internal callers that settle no company-borne fee. */
    public CancellationFee(BigDecimal amount, String reason, String detail) {
        this(amount, reason, detail, FeeBearer.CUSTOMER);
    }

    public CancellationFee {
        Objects.requireNonNull(amount, "amount");
        reason = reason == null ? null : reason.strip();
        detail = detail == null ? null : detail.strip();
        bearer = bearer == null ? FeeBearer.CUSTOMER : bearer;
    }

    /** Whether the company bears it: the customer is settled as with no fee. */
    public boolean borneByCompany() {
        return bearer == FeeBearer.COMPANY;
    }
}
