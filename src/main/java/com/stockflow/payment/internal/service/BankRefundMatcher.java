package com.stockflow.payment.internal.service;

import com.stockflow.payment.internal.domain.BankTransaction;
import com.stockflow.payment.internal.domain.BankTransactionLog;
import com.stockflow.payment.internal.domain.RefundMatch;
import com.stockflow.payment.internal.domain.RefundMatches;
import com.stockflow.payment.internal.domain.RefundRecord;
import com.stockflow.payment.internal.domain.SettlementBook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;

/**
 * Matches money that went out of the bank account to the refunds the Accountant recorded, in both directions (owner
 * decision 2026-12-05, rule L1; {@link RefundMatch} is the rule). It writes through the caller's transaction and starts
 * none: the transfer's own step ({@link BankTransactionService}) and the refund's ({@link RefundService}) each call it
 * inside theirs, so a match is never half made.
 *
 * <p><b>Locks.</b> The module's order puts the bank-feed transaction row first (see {@link BankTransactionService}), and
 * the refund's side keeps it: {@link RefundService#record} and {@code voidRecord} call {@link #lockWaitingFor} /
 * {@link #lockLinkedTo} before they take the order. The transfer's side (a transfer that arrives after the refund) locks
 * the transfer, finds a candidate refund without a lock, then locks the refund record row and checks it again - it
 * takes no order lock, so it can wait for a concurrent void of that refund but never hold what the void needs. Whoever
 * links has the transfer's row lock, which with {@code uk_bank_transaction_refund_record} is why one refund is never
 * matched to two transfers.</p>
 */
@Component
class BankRefundMatcher {

    private static final Logger log = LoggerFactory.getLogger(BankRefundMatcher.class);

    private final BankTransactionLog transactions;
    private final RefundMatches matches;
    private final SettlementBook refunds;
    private final Clock clock;

    BankRefundMatcher(BankTransactionLog transactions, RefundMatches matches, SettlementBook refunds, Clock clock) {
        this.transactions = transactions;
        this.matches = matches;
        this.refunds = refunds;
        this.clock = clock;
    }

    /**
     * The transfer side: a transfer, locked by the caller and still waiting for a refund, is matched to the refund
     * record that names it, if there is one.
     *
     * @return whether it was matched (the caller saves nothing more: the transfer is written here)
     */
    boolean matchTransfer(BankTransaction locked) {
        if (!locked.waitsForRefund() || locked.transfer().bankReference() == null) {
            return false;
        }
        Optional<UUID> candidate = matches.unmatchedRefundFor(locked.transfer().bankReference(), locked.amount());
        if (candidate.isEmpty()) {
            return false;
        }
        // Locked, then read again: the refund may have been voided, or taken by another transfer, since it was found.
        RefundRecord refund = refunds.lockRecord(candidate.get()).orElse(null);
        if (refund == null || !RefundMatch.matches(locked, refund) || matches.isMatched(refund.id())) {
            return false;
        }
        link(locked, refund);
        return true;
    }

    /**
     * The refund side, first step (before the order is locked): the outgoing transfer waiting for the refund about to be
     * recorded, locked, and still waiting once locked.
     */
    Optional<BankTransaction> lockWaitingFor(String reference, BigDecimal amount) {
        return matches.outgoingWaitingFor(reference, amount).flatMap(transactions::lock)
                .filter(t -> RefundMatch.matches(t, reference, amount));
    }

    /** The refund side, last step: the record just written is matched to the transfer locked for it. */
    void link(BankTransaction locked, RefundRecord refund) {
        locked.refundMatched(refund.id(), clock.instant());
        transactions.save(locked);
        log.info("Bank transaction {} matched to refund {} of order {}", locked.id(), refund.reference(),
                refund.orderNumber());
    }

    /** The transfer a refund record was matched to, locked; empty when it was matched to none. */
    Optional<BankTransaction> lockLinkedTo(UUID refundRecordId) {
        return transactions.lockByRefundRecord(refundRecordId);
    }

    /** A refund record was voided: the transfer it was matched to waits for a refund again. */
    void release(BankTransaction locked, RefundRecord voided) {
        locked.refundVoided(voided.reference(), clock.instant());
        transactions.save(locked);
        log.info("Bank transaction {} released: refund {} of order {} was voided", locked.id(), voided.reference(),
                voided.orderNumber());
    }
}
