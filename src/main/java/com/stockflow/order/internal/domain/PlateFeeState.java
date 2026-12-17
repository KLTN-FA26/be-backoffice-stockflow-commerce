package com.stockflow.order.internal.domain;

/**
 * Who pays for the making of a plate set (QUYET-DINH-16-12 C5; SOAT-CODE-12 F1, F5, F6): a stored fact of the set,
 * moved only under the plate locks, never worked out from its history. Before it was stored, "a making nobody pays
 * for" was inferred from a FEE_RELEASED history row an after-commit listener wrote; a making that an order signed
 * before it made, or that a production start made while the release was still on its way, was never charged and
 * nobody was told. Stated again by {@code ck_plate_set_fee_state} and {@code tg_plate_set_transition}.
 *
 * <pre>
 *   OWED ──FEE_RECORDED (the conversion charging it)──▶ CARRIED
 *     ▲──FEE_RELEASED (its order cancelled before the set was made)──┘
 * </pre>
 *
 * <p>NONE and BORNE never move. A set is born OWED when a customer-borne making is decided (a design's approval, a
 * customer's remake, a full set), BORNE when the company bears it, NONE when it is made for every run (each run is
 * charged on its order; nothing is recorded) or was made before the plate fee rule (a backfilled set in use).</p>
 */
public enum PlateFeeState {
    /** Nothing to charge for this making: plates made for every run, or a set made before the rule. */
    NONE,
    /**
     * The customer's, and no live order carries it: the next quote or supplement of a SKU printing with it charges it
     * (whether it is made yet or not), and until then the margin report counts it as the company's.
     */
    OWED,
    /** An order carries it ({@code fee_order_id}): never charged again, even if that order is cancelled once made. */
    CARRIED,
    /** The company bears it ({@code company_borne}): never charged. */
    BORNE
}
