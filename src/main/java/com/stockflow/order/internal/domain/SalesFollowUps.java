package com.stockflow.order.internal.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * What waits on the customer long enough for Sales to be told (kltn-docs 14 §6: "Khách đã ký nhưng chậm thanh toán đợt
 * ON_SIGNING - Sale nhắc"): a contract sent and not signed, an order signed and waiting for the installment on signing.
 * Each names the order's customer: whoever looks after the customer today is told (00 §6, 18 BR-20), not who sent the
 * contract.
 * The newest first, so that a bounded read always reaches the ones that only just crossed the line; those further back
 * were told on an earlier run, and telling them again is a no-op of the inbox.
 */
public interface SalesFollowUps {

    /**
     * The note a voided receipt puts its PAYMENT hold on with ({@code %s} is the receipt's reference). A coordinator may
     * put an order on PAYMENT hold by hand too, for reasons of their own; the follow-up tells the two apart by this note,
     * so that Sales are never told a receipt was voided when none was, nor invited to lift a hold someone raised on
     * purpose.
     */
    String VOIDED_RECEIPT_HOLD_NOTE = "Payment receipt %s voided: the installment on signing is short";

    /** A contract the customer has not signed since {@code sentAt}. */
    record UnsignedContract(UUID contractId, String contractNumber, UUID orderId, String orderNumber,
                            UUID customerId, Instant sentAt) { }

    /** An order waiting for the installment on signing since its contract was signed at {@code signedAt}. */
    record UnpaidOrder(UUID orderId, String orderNumber, UUID contractId, String contractNumber, UUID customerId,
                       Instant signedAt) { }

    /** SENT contracts sent at or before {@code sentBy}, the newest first, at most {@code limit}. */
    List<UnsignedContract> unsignedSince(Instant sentBy, int limit);

    /** PENDING_PAYMENT orders whose contract was signed at or before {@code signedBy}, the newest first. */
    List<UnpaidOrder> unpaidSince(Instant signedBy, int limit);

    /**
     * An order whose next step waits on someone inside (WF-02 FLOW-1..3).
     *
     * @param since when the hold now open was raised, or for a confirmed order when its contract was signed
     */
    record WaitingOrder(UUID orderId, String orderNumber, UUID customerId, Instant since) { }

    /** ON_HOLD orders held for {@code reason} ({@code CREDIT}, {@code PAYMENT}), the newest hold first. */
    List<WaitingOrder> heldFor(String reason, int limit);

    /**
     * ON_HOLD orders whose open PAYMENT hold a voided receipt raised ({@link #VOIDED_RECEIPT_HOLD_NOTE}), the newest
     * hold first; PAYMENT holds raised by hand are left out.
     */
    List<WaitingOrder> heldAfterVoidedReceipt(int limit);

    /** CONFIRMED orders of a signed contract with no shipping warehouse chosen yet, the newest first. */
    List<WaitingOrder> confirmedWithoutWarehouse(int limit);

    /**
     * PENDING_PAYMENT orders of a signed contract (WF-02 CONC-2), the oldest signature first: those the installments may
     * already have paid while the event that would have confirmed them was lost.
     */
    List<UUID> awaitingOnSigning(int limit);

    /**
     * A delivery failure case waiting for Sales' decision (WF-05 redelivery spec R3).
     *
     * @param openedAt     when the carrier reported the goods back (17 §4.15 step 62)
     * @param receiptNumber the return receipt; null while the goods are on their way back
     * @param replyPeriodFrom when the answer period counts from (A5, step 66): the receipt, or the latest ride the
     *                     warehouse missed when later (round 5 R5-4); null before the receipt
     * @param lastMissedRideAt the latest missed ride when it restarted the period, else null - the overdue reminder is
     *                     posted again for each restart (round 6 m6-3)
     * @param replyDays    the days the order's contract gives the customer to answer, or the configured default for a
     *                     contract without the failed-delivery clause
     */
    record AwaitingDecision(UUID caseId, UUID orderId, String orderNumber, UUID customerId, String receiptNumber,
                            Instant openedAt, Instant replyPeriodFrom, Instant lastMissedRideAt, int replyDays) { }

    /**
     * Delivery failure cases Sales must decide, as a case reads it ({@code awaitingDecision}): the newest first; or,
     * with {@code overdueAt}, only those whose answer period ended by then, the longest waiting first.
     *
     * @param defaultReplyDays the days of a contract without the failed-delivery clause
     */
    List<AwaitingDecision> deliveryFailuresAwaitingDecision(int defaultReplyDays, Instant overdueAt, int limit);

    /**
     * A sent quote the customer has neither accepted nor asked to change (quote follow-up A3): its stored status is
     * still SENT, so nothing was answered at this revision.
     *
     * @param revision the revision as sent - each sending is a new one, and is followed up on its own
     */
    record UnansweredQuote(UUID quoteId, String quoteNumber, UUID customerId, int revision, Instant sentAt,
                           Instant validUntil) { }

    /**
     * SENT quotes sent at or before {@code sentBy} and still valid at {@code now} - an expired one waits for nothing
     * (the expiry notice says so) - the newest sending first, at most {@code limit}.
     */
    List<UnansweredQuote> unansweredQuotes(Instant sentBy, Instant now, int limit);
}
