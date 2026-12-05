package com.stockflow.payment.internal.domain;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

/**
 * Candidates for the match between money going out of the bank account and the refunds the Accountant recorded
 * ({@link RefundMatch}, rule L1): the two aggregates live in different tables, and this is the one place that reads across
 * them. It only <em>finds</em>; whoever links re-checks the pair under the locks, because a read here can be a moment old.
 */
public interface RefundMatches {

    /**
     * The oldest outgoing transfer still waiting for a refund (RECEIVED or NEEDS_REVIEW) whose bank reference is
     * {@code reference} (15 BR-03 spelling) and whose amount is {@code amount}.
     */
    Optional<UUID> outgoingWaitingFor(String reference, BigDecimal amount);

    /**
     * The oldest live (RECORDED) refund record whose statement reference is {@code reference} (same spelling rule) and
     * whose amount is {@code amount}, which no transfer is matched to yet.
     */
    Optional<UUID> unmatchedRefundFor(String reference, BigDecimal amount);

    /** Whether a transfer is matched to this refund record already. */
    boolean isMatched(UUID refundRecordId);
}
