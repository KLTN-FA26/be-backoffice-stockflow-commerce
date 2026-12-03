package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * An order of a signed contract became CONFIRMED (kltn-docs 15 BR-07, 17 §4.2 step 1): its contract was signed with
 * nothing due on signing, the installments due on signing were paid, or accounting approved the credit it was held for.
 * The next step is Sales': choose the shipping warehouse, so the stock can be held (flow audit 2026-12-03, L4) - whoever
 * looks after the customer is told at once rather than at the next hourly follow-up run.
 *
 * <p>Not published when an order goes back to CONFIRMED from a hold resolved by hand: it was confirmed already, and that
 * hold has notices of its own. Published by the <b>order</b> module, after commit through the event publication
 * registry. See {@code package-info.java} for the rules on changing this contract.</p>
 *
 * @param route how it was confirmed: {@code CONTRACT_SIGNED}, {@code INSTALLMENT_PAID} or {@code CREDIT_APPROVED}
 */
public record OrderConfirmed(
        UUID orderId,
        String orderNumber,
        UUID customerId,
        String route,
        Instant confirmedAt
) {
}
