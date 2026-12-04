package com.stockflow.design.internal.domain;

import java.util.UUID;

/**
 * A customer's ask to merge designs into a live quote of the same project and address (flow audit 2026-12-03 §4, Q1,
 * Q2, Q12): a project quote request that names the quote. Its state is derived from three columns rather than stored,
 * because the request it is stays an ordinary request in every other respect - one table, one card, one inbox - and
 * the database states the same shape ({@code ck_dpqr_merge_shape}).
 *
 * <pre>
 *   open,   no quote                → NONE      (an ordinary request)
 *   open,   quote, no outcome       → PENDING   (one per quote: uk_design_project_quote_request_merge_pending)
 *   closed, quote, ABSORBED         → ABSORBED
 *   either, quote, DECLINED         → DECLINED  (open: now an ordinary request; closed: its address had one already)
 *   either, quote, WITHDRAWN        → WITHDRAWN (open: SEPARATE; closed: CLOSE)
 * </pre>
 */
public final class MergeAsk {

    /** The longest decline reason ({@code merge_decline_reason}). */
    public static final int MAX_DECLINE_REASON = 500;

    /** What became of a merge ask. */
    public enum Outcome { ABSORBED, DECLINED, WITHDRAWN }

    /** Where a request stands as a merge ask. */
    public enum State { NONE, PENDING, ABSORBED, DECLINED, WITHDRAWN }

    /** What a merge ask does with a design already on the quote: its cartons become the ones asked, or grow by them. */
    public enum OnExisting { REPLACE, ADD }

    /** How the customer takes a waiting ask back (§4.5): closed, or kept as an ordinary request of its address. */
    public enum Withdrawal { CLOSE, SEPARATE }

    private MergeAsk() {
    }

    /** The state of a request that is {@code open} or not, naming {@code mergeQuoteId} (or none) and {@code outcome}. */
    public static State stateOf(boolean open, UUID mergeQuoteId, Outcome outcome) {
        if (mergeQuoteId == null) {
            return State.NONE;
        }
        if (outcome == null) {
            return open ? State.PENDING : State.NONE;
        }
        return switch (outcome) {
            case ABSORBED -> State.ABSORBED;
            case DECLINED -> State.DECLINED;
            case WITHDRAWN -> State.WITHDRAWN;
        };
    }

    /**
     * @throws IllegalStateException unless the ask is still waiting: deciding it twice would lose the first decision
     */
    public static void requirePending(State state, UUID requestId) {
        if (state != State.PENDING) {
            throw new IllegalStateException("Request " + requestId + " is not a merge ask waiting (" + state + ")");
        }
    }

    /**
     * A decline says why, in 1 to {@value #MAX_DECLINE_REASON} characters: the customer reads it on the card.
     *
     * @throws IllegalArgumentException for a blank or longer reason
     */
    public static String requireReason(String reason) {
        String why = reason == null ? "" : reason.strip();
        if (why.isEmpty() || why.length() > MAX_DECLINE_REASON) {
            throw new IllegalArgumentException("A decline reason is 1 to " + MAX_DECLINE_REASON + " characters");
        }
        return why;
    }

    /**
     * The cartons a design takes when asked again on a waiting merge ask (§4.3 step 4, the §3.2 rule): the ones asked
     * now ({@code REPLACE}), or both added ({@code ADD}).
     */
    public static int cartonsAskedAgain(int before, int asked, OnExisting choice) {
        return choice == OnExisting.ADD ? before + asked : asked;
    }
}
