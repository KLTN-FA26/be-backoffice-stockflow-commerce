package com.stockflow.payment.api;

import java.util.UUID;

/**
 * THE public API of the payment module — the only package other modules may import.
 *
 * <p>Declares only what other modules call; every parameter and return type is a record or enum of
 * this package ({@code docs/adding-a-module.md} §1).</p>
 */
public interface PaymentService {

    /**
     * What the customer owes on receivables and whether any is overdue (SCRUM-431). Since 4B-6 it counts the
     * installments of their signed contracts too: what those paid after delivery still owe, not yet due included (15
     * BR-10), and any installment overdue.
     */
    CreditPosition creditPosition(UUID customerId);

    /**
     * {@link #creditPosition} of many customers in one statement, for a list that shows each row's credit beside it
     * (the back office customer list, audit bo-29): a list page asking one customer at a time would be one query per
     * row. The same figures as {@link #creditPosition}, read the same way.
     *
     * @return a position for every distinct id given - a customer that owes nothing, or that payment never heard of,
     *         has a zero position, since payment does not know which customers exist; null or empty in, empty out
     */
    java.util.Map<UUID, CreditPosition> creditPositions(java.util.Collection<UUID> customerIds);

    /**
     * 4B-6 (15 §4.1 step 1): the installments a contract's signature makes, written in the caller's transaction so that
     * they and the signature commit together - the credit check of a contract signed a moment later counts them, and
     * the order waiting for its installment on signing has it to pay at once. The one due on signing is due from the
     * signature. Opening a contract's installments twice opens nothing more.
     */
    void openInstallments(ContractInstallments contract);

    /** Releases due notices after credit approval without changing the installments. */
    void announceDueAfterCreditApproval(UUID orderId);

    /** One bulk read for a portal page, independent of its number of orders. */
    java.util.Map<UUID, InstallmentProgress> installmentProgress(java.util.Collection<UUID> orderIds);

    /** 4B-6: where the order's installments stand; {@link InstallmentStanding#none} for an order without them. */
    InstallmentStanding installmentStanding(UUID orderId);

    /**
     * {@link #installmentStanding} of each of {@code orderIds} in one read, by order id; every id asked is a key. For a
     * page of orders - the cancellation request queue (R5-6) - that would otherwise read the installments order by order.
     */
    java.util.Map<UUID, InstallmentStanding> installmentStandings(java.util.Collection<UUID> orderIds);

    /**
     * Audit bo-17: what each of {@code orderIds} has paid, still owes and owes past its due day, from one read of all
     * their installments, by order id - for a page of the back-office order list. Overdue is read on the business day
     * of today. An order without installments (no contract signed yet) is not a key: it has no figures, which is not
     * the same as owing nothing.
     */
    java.util.Map<UUID, OrderPaymentAmounts> paymentAmounts(java.util.Collection<UUID> orderIds);

    /**
     * 4B-8 (15 BR-08, 09 BR-18, 17 §4.5): what must be paid before the goods of one delivery batch leave - the
     * installments on signing, and those before delivery tied to that batch or to none. A batch's handover waits for
     * its own installment, not for those of the batches after it.
     * A live Sales handover grant returns zero for that batch's gate only; the installment standing, credit,
     * receivables and reminders continue to report the unpaid debt.
     */
    java.math.BigDecimal dueBeforeHandover(UUID orderId, UUID deliveryBatchId);

    /**
     * 4B-9 (15 §4.6 step 18, BR-15): a contract order was cancelled. Its installments not paid in full are cancelled;
     * the money collected on them pays the fee first, the rest is to be refunded, and a shortfall becomes the
     * cancellation fee item, due from the cancellation day. Written in the caller's transaction, after the order's row
     * lock (orders, then installments - the order every money movement keeps), so the cancellation and its money commit
     * together. Settling a cancellation twice settles nothing more.
     *
     * @return empty for an order without installments (no signed contract)
     */
    java.util.Optional<OrderSettlementResult> settleCancellation(SettleCancellationCommand command);

    /**
     * 4B-9 (15 §4.6 step 19, BR-16): the rest of a contract order was closed. What its installments still owe is
     * lowered by the goods closed - those tied to a batch the closure closed (none of its goods handed over, WF-05
     * TT-5) first, then the latest - so the customer never
     * pays more than the goods received and the fees; what was paid above that pays the closure's fee first and the
     * rest is to be refunded; a shortfall becomes the cancellation fee item. The fee lines stay owed (D30, D32) - but
     * when the closure leaves an order whose shipments came back or were lost with nothing delivered and nothing more to
     * deliver ({@link SettleRemainderClosureCommand#shippingFee}), what they left of the shipping fee is waived with
     * it, as with the last shipment back (Q-19 edge, owner 2026-11-23), and returned as
     * {@link OrderSettlementResult#shippingFeeWaived} for the order to keep. In the caller's transaction, after the
     * order's lock; once per closure.
     *
     * @return empty for an order without installments
     */
    java.util.Optional<OrderSettlementResult> settleRemainderClosure(SettleRemainderClosureCommand command);

    /**
     * 4D-3 (17 §4.10 step 40; 15 §4.5 step 15, BR-14): goods that came back on a return are refunded. What they were
     * worth comes off what the order's installments still owe for goods the customer has - the returned batch's
     * first, then after delivery first, the latest first, never a batch still to come while paid money is left to hand
     * back (WF-05 TT-5) - and what was paid already is to be refunded; the accountant records the refund made (15 §4.5
     * step 16). No fee. In the
     * caller's transaction, after the order's lock (orders, then installments); once per return.
     *
     * @return empty for an order without installments (no signed contract)
     */
    java.util.Optional<OrderSettlementResult> settleReturn(SettleReturnCommand command);

    /**
     * WF-05 decisions Q-2, Q-7, Q-12 (BE-03, BE-14, BE-17): the units of a shipment the carrier brought back, or lost,
     * were closed. Settled as a customer's return is: their value comes off the installments of the shipment's own
     * batch first, then the older debt; what was paid above that is to be refunded, up to what was collected; the
     * installments of batches still to come are lowered last. No fee. The plate fee lines are never lowered; the
     * shipping fee is, by this shipment's goods' share of the order's goods (Q-19, owner 2026-11-23: one shipment of
     * three equal ones brought back waives a third of it, all of them the whole fee) - or by all that is left of it when
     * the order ends with nothing delivered, even with part of it closed before it shipped (the Q-19 edge, owner
     * 2026-11-23) - which payment works out from {@link SettleShipmentReturnCommand#shippingFee} and the order's earlier
     * settlements, and returns as
     * {@link OrderSettlementResult#shippingFeeWaived} for the order to keep. Kind {@code SHIPMENT_RETURNED}. In the
     * caller's transaction ({@code Propagation.MANDATORY}), after the order's lock (orders, then installments); once
     * per {@code sourceId}, and once per shipment - a second closure of the same shipment settles nothing more and
     * returns the first, its waiver included.
     *
     * <p>The installments paid after delivery are not reached here: that waits for the order's
     * {@code ShipmentReturnSettled}, after commit, which reads when the order counts as delivered.</p>
     *
     * @return empty for an order without installments (no signed contract), or for a closure worth nothing
     */
    java.util.Optional<OrderSettlementResult> settleShipmentReturn(SettleShipmentReturnCommand command);

    /** 4D-3 (15 §5.3): what the order's settlements made refundable and what was refunded; zero for none. */
    RefundProgress refundProgress(UUID orderId);

    /**
     * TT-4: why the refund record was voided, as the accountant wrote it - what the order's status history says when
     * the void takes a refunded order back to RETURNED ({@code OrderRefundRecorded.voidedRecordId}; the event carries
     * the id, not the text). In the caller's transaction.
     *
     * @return empty for no such record, or one not voided
     */
    java.util.Optional<String> refundVoidReason(UUID refundRecordId);

    /**
     * The account customers transfer to (SCRUM-193), from this deployment's configuration; empty while any of its parts
     * is not set, so a customer is never shown half an account - or a demo one.
     */
    java.util.Optional<CompanyBankAccount> companyBankAccount();
}
