package com.stockflow.payment.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/**
 * One installment of a signed contract's payment plan (kltn-docs 15 §4.1, §5.1): made when the contract is signed, as
 * the plan row says - amount, milestone, days to pay, the delivery batch it is tied to - and never changed after. Its
 * milestone comes once ({@link #reach}) - unless it is paid after delivery and the delivery it counted from is
 * corrected to a failure, which takes the milestone back ({@link #withdrawMilestone}) until the goods are delivered
 * again, or the order comes to count as delivered in full from another day, which moves it ({@link #redate}); receipts
 * pay it ({@link #pay}), a voided receipt takes that back
 * ({@link #unpay}); the unpaid installments of a cancelled order are {@link #cancel cancelled}, and a closure of the
 * rest of the order takes off what the goods closed were worth ({@link #reduce}, 4B-9).
 *
 * <p>A cancellation fee the money collected did not cover is an installment too ({@link #openFee}, milestone
 * {@link InstallmentMilestone#CANCELLATION_FEE}): 15 §5.1 gives it the same lifecycle starting from DUE, so receipts,
 * the nightly overdue sweep and the credit check (BR-10) take it as they take any installment. It names no plan row.
 * So does the surcharge of an address change after signing ({@link #openAddressChangeFee}).</p>
 *
 * <p>The status always says what the money and the milestone say ({@code ck_installment_status_facts}). Being overdue
 * is not a status but a flag worked out from the due day ({@link #overdue}; WF-05 fix plan, section 8): what the next
 * credit check needs to know (BR-11) is read the same way, so an overdue installment paid in part reads PARTIALLY_PAID
 * and is still overdue for what is left. What a closure took off counts as settled: paid in part and the rest taken
 * off, it is PAID; taken off whole with nothing paid, it is no longer owed - CANCELLED.</p>
 */
public final class Installment {

    /** A contract's plan has at most 20 rows (14 BR-13); its fee items come after them. */
    public static final int FIRST_FEE_SEQ = 21;
    public static final int LAST_FEE_SEQ = 40;

    private final UUID id;
    private final UUID contractId;
    private final UUID contractInstallmentId;
    private final UUID orderId;
    private final UUID customerId;
    private final String contractNumber;
    private final String orderNumber;
    private final int seq;
    private final String name;
    private final InstallmentMilestone milestone;
    private final UUID deliveryBatchId;
    private final Integer deliveryBatchSeq;
    private BigDecimal amount;
    private BigDecimal paidAmount;
    private BigDecimal reducedAmount;
    private final String currency;
    private final Integer dueDays;
    private Instant reachedAt;
    private LocalDate dueDate;
    private InstallmentStatus status;
    private Instant paidAt;
    private Instant cancelledAt;
    private final long version;
    /** P8 (15 BR-38): ORIGINAL once split; REMAINDER for the "phần còn lại" row; null otherwise. */
    private SplitRole splitRole;
    /** P8: the original a remainder was split from; null for every other installment. */
    private final UUID parentInstallmentId;
    /** P8 (BR-34, TT-6): why it fell due when that is not its milestone; null otherwise. */
    private DueBasis dueBasis;

    /** P8 (15 BR-38, TT-10): how an installment after delivery stands in a split by the cartons received. */
    public enum SplitRole { ORIGINAL, REMAINDER }

    /**
     * P8: an installment due for another reason than its milestone - Sales decided to keep the goods of a failed
     * delivery for the customer (17 §4.15, 15 BR-34, TT-6), so it is due from the decision day, the money paid an
     * advance; no later delivery moves that day.
     */
    public enum DueBasis { HOLD_FOR_CUSTOMER }

    /** A remainder is numbered 40 after its original (41..60), past the plan rows and the fee items. */
    public static final int REMAINDER_SEQ_OFFSET = 40;

    /** Restores one as stored, nothing taken off it by a closure. */
    public Installment(UUID id, UUID contractId, UUID contractInstallmentId, UUID orderId, UUID customerId,
                       String contractNumber, String orderNumber, int seq, String name, InstallmentMilestone milestone,
                       UUID deliveryBatchId, Integer deliveryBatchSeq, BigDecimal amount, BigDecimal paidAmount,
                       String currency, Integer dueDays, Instant reachedAt, LocalDate dueDate, InstallmentStatus status,
                       Instant paidAt, Instant cancelledAt, long version) {
        this(id, contractId, contractInstallmentId, orderId, customerId, contractNumber, orderNumber, seq, name,
                milestone, deliveryBatchId, deliveryBatchSeq, amount, paidAmount, BigDecimal.ZERO, currency, dueDays,
                reachedAt, dueDate, status, paidAt, cancelledAt, version);
    }

    /** Restores one as stored. */
    public Installment(UUID id, UUID contractId, UUID contractInstallmentId, UUID orderId, UUID customerId,
                       String contractNumber, String orderNumber, int seq, String name, InstallmentMilestone milestone,
                       UUID deliveryBatchId, Integer deliveryBatchSeq, BigDecimal amount, BigDecimal paidAmount,
                       BigDecimal reducedAmount, String currency, Integer dueDays, Instant reachedAt, LocalDate dueDate,
                       InstallmentStatus status, Instant paidAt, Instant cancelledAt, long version) {
        this(id, contractId, contractInstallmentId, orderId, customerId, contractNumber, orderNumber, seq, name,
                milestone, deliveryBatchId, deliveryBatchSeq, amount, paidAmount, reducedAmount, currency, dueDays,
                reachedAt, dueDate, status, paidAt, cancelledAt, version, null, null, null);
    }

    /**
     * Restores one as stored, with where it stands in a split (P8, 15 BR-38) and why it fell due when that is not its
     * milestone ({@link DueBasis}).
     */
    public Installment(UUID id, UUID contractId, UUID contractInstallmentId, UUID orderId, UUID customerId,
                       String contractNumber, String orderNumber, int seq, String name, InstallmentMilestone milestone,
                       UUID deliveryBatchId, Integer deliveryBatchSeq, BigDecimal amount, BigDecimal paidAmount,
                       BigDecimal reducedAmount, String currency, Integer dueDays, Instant reachedAt, LocalDate dueDate,
                       InstallmentStatus status, Instant paidAt, Instant cancelledAt, long version,
                       SplitRole splitRole, UUID parentInstallmentId, DueBasis dueBasis) {
        this.splitRole = splitRole;
        this.parentInstallmentId = parentInstallmentId;
        this.dueBasis = dueBasis;
        if ((splitRole == SplitRole.REMAINDER) != (parentInstallmentId != null)) {
            throw new IllegalArgumentException("Only a remainder names the installment it was split from");
        }
        this.id = Objects.requireNonNull(id, "id");
        this.contractId = Objects.requireNonNull(contractId, "contractId");
        this.milestone = Objects.requireNonNull(milestone, "milestone");
        // ck_installment_fee_item: a fee item names no plan row, nor does a remainder; every other names its own.
        if ((milestone.feeItem() || splitRole == SplitRole.REMAINDER) != (contractInstallmentId == null)) {
            throw new IllegalArgumentException("Only a fee item or a remainder has no plan row");
        }
        this.contractInstallmentId = contractInstallmentId;
        this.orderId = Objects.requireNonNull(orderId, "orderId");
        this.customerId = Objects.requireNonNull(customerId, "customerId");
        this.contractNumber = Objects.requireNonNull(contractNumber, "contractNumber");
        this.orderNumber = Objects.requireNonNull(orderNumber, "orderNumber");
        this.seq = seq;
        this.name = Objects.requireNonNull(name, "name");
        this.deliveryBatchId = deliveryBatchId;
        this.deliveryBatchSeq = deliveryBatchSeq;
        this.amount = Objects.requireNonNull(amount, "amount");
        this.paidAmount = paidAmount == null ? BigDecimal.ZERO : paidAmount;
        this.reducedAmount = reducedAmount == null ? BigDecimal.ZERO : reducedAmount;
        this.currency = Objects.requireNonNull(currency, "currency");
        if (milestone.feeItem() && !Integer.valueOf(0).equals(dueDays) && !Integer.valueOf(3).equals(dueDays)) {
            throw new IllegalArgumentException("Fee items allow historical zero days or three days to pay");
        }
        this.dueDays = dueDays;
        this.reachedAt = reachedAt;
        this.dueDate = dueDate;
        this.status = Objects.requireNonNull(status, "status");
        this.paidAt = paidAt;
        this.cancelledAt = cancelledAt;
        this.version = version;
        // ck_installment_status: overdue is a flag, never a stored status (V20261121000100).
        if (status == InstallmentStatus.OVERDUE) {
            throw new IllegalArgumentException("OVERDUE is historical: an installment is overdue by its due day");
        }
        if (amount.signum() <= 0) {
            throw new IllegalArgumentException("An installment is owed money");
        }
        if ((milestone == InstallmentMilestone.BEFORE_DELIVERY) != (dueDays == null)) {
            throw new IllegalArgumentException("Only an installment paid before delivery has no days to pay");
        }
    }

    /**
     * The installment the signed plan's row {@code contractInstallmentId} makes (15 §4.1 step 1): NOT_DUE. One due on
     * signing is {@link #reach reached} at once by whoever opens the plan.
     */
    public static Installment open(UUID contractId, UUID contractInstallmentId, UUID orderId, UUID customerId,
                                   String contractNumber, String orderNumber, int seq, String name,
                                   InstallmentMilestone milestone, UUID deliveryBatchId, Integer deliveryBatchSeq,
                                   BigDecimal amount, String currency, Integer dueDays) {
        return new Installment(Identifiers.newId(), contractId, Objects.requireNonNull(contractInstallmentId,
                "contractInstallmentId"), orderId, customerId, contractNumber, orderNumber, seq, name, milestone,
                deliveryBatchId, deliveryBatchSeq, amount, BigDecimal.ZERO, currency, dueDays, null, null,
                InstallmentStatus.NOT_DUE, null, null, 0L);
    }

    /**
     * The cancellation fee item (15 §4.6 step 18, §5.1): the part of a fee the money collected did not cover, which the
     * customer pays by receipt like an installment. Three days to pay from opening (owner decision 2026-12-05)
     * allow time to act on the notice.
     *
     * @param seq {@link #FIRST_FEE_SEQ} for the contract's first fee item, then on
     */
    public static Installment openFee(Installment ofContract, int seq, String name, BigDecimal owed, Instant at,
                                      LocalDate day) {
        return openFee(InstallmentMilestone.CANCELLATION_FEE, ofContract, seq, name, owed, at, day);
    }

    /**
     * The address change surcharge's fee item (HOP-DONG-API-2 §C3.1): the surcharge agreed when the delivery address of
     * the signed contract's order changed, with its VAT ({@code owed}), with three days to pay from opening - as a
     * cancellation fee item is, and numbered among the contract's fee items. Unlike one, a whole cancellation of the
     * order cancels it while unpaid ({@link #cancel}).
     *
     * @param seq the contract's next free fee item number, {@link #FIRST_FEE_SEQ} to {@link #LAST_FEE_SEQ}
     */
    public static Installment openAddressChangeFee(Installment ofContract, int seq, String name, BigDecimal owed,
                                                   Instant at, LocalDate day) {
        return openFee(InstallmentMilestone.ADDRESS_CHANGE_FEE, ofContract, seq, name, owed, at, day);
    }

    /**
     * The redelivery fee's item (WF-05 redelivery spec PR 2, 15 §4.10): the fee of a delivery failure case with the VAT
     * fixed at Sales' decision ({@code owed}), with three days to pay from the outcome of the trip that delivered again
     * (delivered, or failed through the customer). A fee item like a cancellation fee's: never lowered by a closure
     * ({@code ck_installment_fee_item}); cancelled, paid or not, when the facts of its trip no longer make it due
     * ({@link #cancelFailedTripFee}; round 3).
     *
     * @param seq the contract's next free fee item number, {@link #FIRST_FEE_SEQ} to {@link #LAST_FEE_SEQ}
     */
    public static Installment openFailedTripFee(Installment ofContract, int seq, String name, BigDecimal owed,
                                                Instant at, LocalDate day) {
        return openFee(InstallmentMilestone.FAILED_TRIP_FEE, ofContract, seq, name, owed, at, day);
    }

    /**
     * The number the contract's next fee item takes: after its last fee item, {@link #FIRST_FEE_SEQ} for the first -
     * whichever kind the earlier ones are, since they share the range ({@code uk_installment_seq}).
     *
     * @param ofContract the contract's installments, fee items included
     * @throws com.stockflow.common.error.BusinessException {@code CONTRACT_FEE_ITEMS_EXHAUSTED} past
     *         {@link #LAST_FEE_SEQ}: the contract has no room for another fee item - a 409 the caller's action answers,
     *         never a 500 (round 6 m6-2)
     */
    public static int nextFeeSeq(java.util.List<Installment> ofContract) {
        int seq = ofContract.stream().filter(Installment::isFeeItem).mapToInt(Installment::seq)
                .max().orElse(FIRST_FEE_SEQ - 1) + 1;
        if (seq > LAST_FEE_SEQ) {
            throw new BusinessException(
                    ErrorCode.CONTRACT_FEE_ITEMS_EXHAUSTED,
                    "Contract %s has no room for another fee item".formatted(
                            ofContract.isEmpty() ? "?" : ofContract.getFirst().contractNumber()));
        }
        return seq;
    }

    private static Installment openFee(InstallmentMilestone kind, Installment ofContract, int seq, String name,
                                       BigDecimal owed, Instant at, LocalDate day) {
        Objects.requireNonNull(ofContract, "ofContract");
        if (seq < FIRST_FEE_SEQ || seq > LAST_FEE_SEQ) {
            throw new IllegalArgumentException("A fee item is numbered %d to %d, not %d"
                    .formatted(FIRST_FEE_SEQ, LAST_FEE_SEQ, seq));
        }
        Installment fee = new Installment(Identifiers.newId(), ofContract.contractId, null, ofContract.orderId,
                ofContract.customerId, ofContract.contractNumber, ofContract.orderNumber, seq, name,
                kind, null, null, owed, BigDecimal.ZERO, ofContract.currency, 3, null,
                null, InstallmentStatus.NOT_DUE, null, null, 0L);
        fee.reach(at, day);
        return fee;
    }

    /**
     * Its milestone came on {@code day} (15 §4.1 step 2): due from then on, and by {@code day} plus its days to pay
     * unless it is paid before delivery, which has no due day. Paid early, it keeps PARTIALLY_PAID or PAID and from now
     * on has a due day (step 3). A milestone comes once - unless a delivery it counted from is corrected to a failure
     * ({@link #withdrawMilestone}), after which the next delivery reaches it again; a cancelled installment stays
     * cancelled.
     *
     * @return whether anything changed
     */
    public boolean reach(Instant at, LocalDate day) {
        Objects.requireNonNull(at, "at");
        Objects.requireNonNull(day, "day");
        if (reachedAt != null || status == InstallmentStatus.CANCELLED) {
            return false;
        }
        this.reachedAt = at;
        this.dueDate = milestone == InstallmentMilestone.BEFORE_DELIVERY ? null : day.plusDays(dueDays);
        if (status == InstallmentStatus.NOT_DUE) {
            this.status = InstallmentStatus.DUE;
        }
        return true;
    }

    /**
     * WF-05 BE-04 (decision Q-3): the order counts as delivered in full from another moment than the one it was reached
     * from - a delivery recorded after a later one, a return or a loss closed after the last delivery (the later of the
     * two is the day, Q-3), a delivery corrected and made again. Reached once and never moved, the customer was due -
     * and overdue - from a stale day: up to fifteen days early, the credit hold and the return window following it
     * (audit M-3). Only after delivery, reached and still owing, as {@link #withdrawMilestone}; status unchanged - DUE
     * stays DUE, PARTIALLY_PAID keeps what was paid. {@code ck_installment_status_facts} and
     * {@code check_installment_transition} allow exactly this move.
     *
     * @return whether anything changed (false: not such an installment, or already from {@code at})
     */
    public boolean redate(Instant at, LocalDate day) {
        Objects.requireNonNull(at, "at");
        Objects.requireNonNull(day, "day");
        if (milestone != InstallmentMilestone.AFTER_DELIVERY || reachedAt == null
                || status == InstallmentStatus.PAID || status == InstallmentStatus.CANCELLED) {
            return false;
        }
        LocalDate due = day.plusDays(dueDays);
        if (at.equals(reachedAt) && due.equals(dueDate)) {
            return false;
        }
        this.reachedAt = at;
        this.dueDate = due;
        return true;
    }

    /**
     * The delivery its milestone counted from did not happen after all: the carrier reported it delivered and the
     * warehouse manager corrected that to a failure (kltn-docs 09 §4.3 step 5; E17: the milestone of an installment
     * paid after delivery "tính lại theo kết quả mới"; WF-05 GH-3). Only after delivery - the one milestone a
     * correction undoes. It has no due day any more: DUE goes back to NOT_DUE, and PARTIALLY_PAID keeps what was paid,
     * as an installment paid early does (15 §4.1 step 3). Overdue, the receivable or committed figure of
     * {@code ReceivablesAdapter} and the credit check ({@code InstallmentBook.overdue}) are all read from the due day,
     * none from a stored flag, so the customer is no longer overdue for goods they never received. The next delivery
     * {@link #reach reaches} it again, from that delivery's own day.
     *
     * <p>A paid one keeps what it has: it owes nothing, so its due day decides nothing. A cancelled one is final.</p>
     *
     * @return whether anything changed
     */
    public boolean withdrawMilestone() {
        if (milestone != InstallmentMilestone.AFTER_DELIVERY || reachedAt == null
                || status == InstallmentStatus.PAID || status == InstallmentStatus.CANCELLED) {
            return false;
        }
        this.reachedAt = null;
        this.dueDate = null;
        if (status == InstallmentStatus.DUE) {
            this.status = InstallmentStatus.NOT_DUE;
        }
        return true;
    }

    /**
     * A receipt line pays {@code money} of it (15 §4.2 step 6-7): never more than it still owes (BR-05: nothing is left
     * over), never once it is paid in full or cancelled. Paid in full it is PAID; short of that it is PARTIALLY_PAID -
     * past its due day too: it is then {@link #overdue} for what is left, which the status no longer hides.
     *
     * @throws BusinessException {@code INSTALLMENT_NOT_PAYABLE}; {@code PAYMENT_RECEIPT_EXCEEDS_OUTSTANDING}
     */
    public void pay(BigDecimal money, Instant at) {
        Objects.requireNonNull(money, "money");
        if (money.signum() <= 0) {
            throw new IllegalArgumentException("A receipt line pays money");
        }
        if (!status.takesMoney()) {
            throw notPayable();
        }
        if (money.compareTo(outstanding()) > 0) {
            throw new BusinessException(ErrorCode.PAYMENT_RECEIPT_EXCEEDS_OUTSTANDING,
                    "Installment %d of contract %s still owes %s %s, not %s".formatted(seq, contractNumber,
                            outstanding().toPlainString(), currency, money.toPlainString()), java.util.List.of(),
                    java.util.Map.of("installmentId", id, "outstanding", outstanding(), "currency", currency),
                    "refusal.payment.exceedsOutstanding", seq, contractNumber, outstanding(), money);
        }
        this.paidAmount = paidAmount.add(money);
        if (paidAmount.add(reducedAmount).compareTo(amount) == 0) {
            this.status = InstallmentStatus.PAID;
            this.paidAt = Objects.requireNonNull(at, "at");
        } else {
            this.status = InstallmentStatus.PARTIALLY_PAID;
        }
    }

    /**
     * A receipt that paid {@code money} of it was voided (15 §4.4 step 12): the money no longer counts, and the status
     * says again what is left - PARTIALLY_PAID, DUE or NOT_DUE. Whether it is overdue again is the due day's to say
     * ({@link #overdue}), not this method's.
     */
    public void unpay(BigDecimal money) {
        Objects.requireNonNull(money, "money");
        if (status == InstallmentStatus.CANCELLED) {
            throw new IllegalStateException("Installment %d of contract %s is cancelled; its receipts stay"
                    .formatted(seq, contractNumber));
        }
        if (money.signum() <= 0 || money.compareTo(paidAmount) > 0) {
            throw new IllegalStateException("Installment %d of contract %s was paid %s, not %s".formatted(seq,
                    contractNumber, paidAmount.toPlainString(), money.toPlainString()));
        }
        this.paidAmount = paidAmount.subtract(money);
        this.paidAt = null;
        if (paidAmount.signum() > 0) {
            this.status = InstallmentStatus.PARTIALLY_PAID;
        } else {
            this.status = reachedAt != null ? InstallmentStatus.DUE : InstallmentStatus.NOT_DUE;
        }
    }

    /**
     * {@code INSTALLMENT_NOT_PAYABLE}: it is paid or cancelled. A fee item is named by its kind ("the cancellation fee"),
     * not by its number: its seq starts at {@link #FIRST_FEE_SEQ}, and "installment 21" means nothing to the customer
     * reading it (WF-02 r6, owner question 12). The status and the kind go in as enums, read as their labels.
     */
    public BusinessException notPayable() {
        if (isFeeItem()) {
            return new BusinessException(ErrorCode.INSTALLMENT_NOT_PAYABLE, "The %s of contract %s is %s"
                    .formatted(milestone, contractNumber, status))
                    .localized("refusal.payment.feeNotPayable", milestone, contractNumber, status);
        }
        return new BusinessException(ErrorCode.INSTALLMENT_NOT_PAYABLE, "Installment %d of contract %s is %s"
                .formatted(seq, contractNumber, status))
                .localized("refusal.payment.notPayable", seq, contractNumber, status);
    }

    /**
     * Its order was cancelled (15 §4.6 step 18, BR-15): not paid in full, it is no longer owed. What it was paid stays
     * on it: the cancellation's settlement counts it as collected ({@link OrderSettlement#cancel}). A paid one stays
     * PAID. A cancellation fee item (or a failed trip's) is never cancelled: its order is cancelled or closed already,
     * and the fee is what is still owed. The address change surcharge is, as a row of the plan is
     * ({@link InstallmentMilestone#followsCancellation}): a cancellation always precedes the first label, so no trip to
     * the new address was made, and the surcharge follows the shipping fee line the cancellation stops collecting
     * (HOP-DONG-API-2 §C3.1).
     *
     * @return whether it was cancelled now
     */
    /**
     * WF-05 redelivery review round 3: a redelivery fee item the facts of its trip no longer make due is cancelled,
     * paid or not - the one way a {@code FAILED_TRIP_FEE} item stops being owed. What was paid stays recorded on it
     * ({@link #paidAmount}); the delivery failure case owes it back.
     *
     * @return whether it was cancelled now; false when cancelled already or not that kind of item
     */
    public boolean cancelFailedTripFee(Instant at) {
        if (milestone != InstallmentMilestone.FAILED_TRIP_FEE || status == InstallmentStatus.CANCELLED) {
            return false;
        }
        // Round 4 R4-2: one paid in full too - "paid" is no longer its status (ck_installment_status_facts).
        this.paidAt = null;
        this.status = InstallmentStatus.CANCELLED;
        this.cancelledAt = Objects.requireNonNull(at, "at");
        return true;
    }

    public boolean cancel(Instant at) {
        if (status == InstallmentStatus.PAID || status == InstallmentStatus.CANCELLED
                || !milestone.followsCancellation()) {
            return false;
        }
        this.status = InstallmentStatus.CANCELLED;
        this.cancelledAt = Objects.requireNonNull(at, "at");
        return true;
    }

    /**
     * A closure of the rest of the order takes {@code money} off what it still owes (15 §4.6 step 19, BR-16): the
     * customer never pays more than the goods they received and the fees. Never more than it still owes, never a fee
     * item. Settled by it - nothing left to pay - it is PAID when it was paid something, else no longer owed: CANCELLED.
     */
    public void reduce(BigDecimal money, Instant at) {
        Objects.requireNonNull(money, "money");
        Objects.requireNonNull(at, "at");
        if (isFeeItem() || !status.takesMoney()) {
            throw new IllegalStateException("Installment %d of contract %s is %s; nothing is taken off it"
                    .formatted(seq, contractNumber, isFeeItem() ? "a fee item" : status));
        }
        if (money.signum() <= 0 || money.compareTo(outstanding()) > 0) {
            throw new IllegalStateException("Installment %d of contract %s owes %s, %s cannot be taken off"
                    .formatted(seq, contractNumber, outstanding().toPlainString(), money.toPlainString()));
        }
        this.reducedAmount = reducedAmount.add(money);
        if (paidAmount.add(reducedAmount).compareTo(amount) == 0) {
            if (paidAmount.signum() > 0) {
                this.status = InstallmentStatus.PAID;
                this.paidAt = at;
            } else {
                this.status = InstallmentStatus.CANCELLED;
                this.cancelledAt = at;
            }
        }
    }

    /**
     * Whether it is overdue on {@code today} (15 §4.1 step 4, §4.3 step 9; WF-05 fix plan, section 8): its due day is
     * past and it still owes. Worked out, never stored: an installment paid before delivery has no due day and is never
     * overdue, one paid in full or cancelled owes nothing. The credit check ({@code InstallmentBook.overdue}) and
     * {@code payment.installment_is_overdue} in the database say the same.
     */
    public boolean overdue(LocalDate today) {
        Objects.requireNonNull(today, "today");
        return dueDate != null && dueDate.isBefore(today) && status.takesMoney();
    }

    /** How many days past its due day it is still owing on {@code today}; 0 when it is not {@link #overdue}. */
    public int daysOverdue(LocalDate today) {
        return overdue(today) ? (int) java.time.temporal.ChronoUnit.DAYS.between(dueDate, today) : 0;
    }

    /** What it still owes: its amount less what was paid and taken off; zero once paid or cancelled. */
    public BigDecimal outstanding() {
        return status == InstallmentStatus.CANCELLED ? BigDecimal.ZERO
                : amount.subtract(paidAmount).subtract(reducedAmount);
    }

    /** What it is owed now: its amount less what closures took off (15 §4.6 step 19). */
    public BigDecimal owedAmount() {
        return amount.subtract(reducedAmount);
    }

    // ---- P8: the split by the cartons received (15 §4.1 step 2a, BR-38), the hold for the customer (BR-34) ------------

    /**
     * Whether it may be split now (15 BR-38): paid after delivery, tied to a delivery batch, a row of the plan not split
     * yet, its milestone not come and not due for another reason, not cancelled.
     */
    public boolean splittable() {
        return milestone == InstallmentMilestone.AFTER_DELIVERY && deliveryBatchId != null && splitRole == null
                && dueBasis == null && reachedAt == null && status != InstallmentStatus.CANCELLED
                && contractInstallmentId != null;
    }

    /**
     * Splits it by the cartons received (15 §4.1 step 2a, BR-38, TT-10): this one keeps {@code share} - what the
     * cartons received are worth of what it is owed, rounded down by the caller so the odd dong goes to the remainder -
     * and is due from {@code day} plus its days, as a full delivery would be; the rest is a new REMAINDER of the same
     * batch, milestone and days, not due until the batch is delivered in full (the make-up delivery, or the
     * reduction). What the customer paid early belongs to this one first: paid above the share, this one keeps what was
     * paid - PAID - and the remainder is only what is still unpaid, which is the same money owed by the same days as
     * moving the excess across, without moving a receipt line ({@code check_installment_paid}).
     *
     * @return the remainder to save with it; empty when nothing is left over (paid in full, or the share is all of it) -
     *         this one is then only reached - or when nothing was received and nothing paid: it waits whole
     */
    public java.util.Optional<Installment> split(BigDecimal share, Instant at, LocalDate day, String remainderName) {
        Objects.requireNonNull(share, "share");
        if (!splittable()) {
            throw new IllegalStateException("Installment %d of contract %s is not split now".formatted(seq,
                    contractNumber));
        }
        BigDecimal owed = amount.subtract(reducedAmount);
        BigDecimal keep = share.max(paidAmount).min(owed);
        BigDecimal rest = owed.subtract(keep);
        if (keep.signum() <= 0) {
            return java.util.Optional.empty();
        }
        if (rest.signum() <= 0) {
            reach(at, day);
            return java.util.Optional.empty();
        }
        Installment remainder = new Installment(Identifiers.newId(), contractId, null, orderId, customerId,
                contractNumber, orderNumber, seq + REMAINDER_SEQ_OFFSET, Objects.requireNonNull(remainderName),
                milestone, deliveryBatchId, deliveryBatchSeq, rest, BigDecimal.ZERO, BigDecimal.ZERO, currency, dueDays,
                null, null, InstallmentStatus.NOT_DUE, null, null, 0L, SplitRole.REMAINDER, id, null);
        this.amount = keep.add(reducedAmount);
        this.splitRole = SplitRole.ORIGINAL;
        settle(at);
        reach(at, day);
        return java.util.Optional.of(remainder);
    }

    /**
     * The cartons received were corrected while a shortfall remains (TT-20, 15 §4.6 step 19d): the original keeps
     * {@code share} of what the two are owed together, as {@link #split} worked it out - never below what it was paid,
     * never leaving the remainder below what it was paid and had taken off, nor empty. Only while the remainder is not
     * due: once the make-up delivery made it due, the two stand as they are.
     *
     * @return whether money moved between them
     */
    public boolean resplit(Installment remainder, BigDecimal share, Instant at) {
        Objects.requireNonNull(remainder, "remainder");
        Objects.requireNonNull(share, "share");
        if (splitRole != SplitRole.ORIGINAL || remainder.splitRole != SplitRole.REMAINDER
                || !id.equals(remainder.parentInstallmentId)) {
            throw new IllegalArgumentException("Not an original and its remainder");
        }
        if (remainder.reachedAt != null || !remainder.status.takesMoney() || status == InstallmentStatus.CANCELLED) {
            return false;
        }
        BigDecimal mine = amount.subtract(reducedAmount);
        BigDecimal theirs = remainder.amount.subtract(remainder.reducedAmount);
        BigDecimal total = mine.add(theirs);
        BigDecimal upper = total.subtract(remainder.paidAmount);
        if (remainder.paidAmount.signum() == 0 && remainder.reducedAmount.signum() == 0) {
            upper = upper.subtract(BigDecimal.ONE);
        }
        BigDecimal target = share.max(paidAmount).min(upper).max(paidAmount);
        BigDecimal delta = target.subtract(mine);
        if (delta.signum() == 0) {
            return false;
        }
        this.amount = amount.add(delta);
        remainder.amount = remainder.amount.subtract(delta);
        settle(at);
        remainder.settle(at);
        return true;
    }

    /** After its amount moved: PAID exactly when paid and taken off cover it, PARTIALLY_PAID when they no longer do. */
    private void settle(Instant at) {
        boolean covered = paidAmount.add(reducedAmount).compareTo(amount) == 0;
        if (covered && paidAmount.signum() > 0 && status != InstallmentStatus.PAID) {
            this.status = InstallmentStatus.PAID;
            this.paidAt = at;
        } else if (!covered && status == InstallmentStatus.PAID) {
            this.status = InstallmentStatus.PARTIALLY_PAID;
            this.paidAt = null;
        } else if (covered && paidAmount.signum() == 0 && status.takesMoney()) {
            this.status = InstallmentStatus.CANCELLED;
            this.cancelledAt = at;
        }
    }

    /**
     * Sales decided to keep the goods of a failed delivery for the customer (17 §4.15, 15 BR-34, TT-6): paid after
     * delivery and not due yet, it is due from {@code day} plus its days, and stays due from then whatever the later
     * deliveries say - the money is paid ahead of the invoice.
     *
     * @return whether it fell due now
     */
    public boolean reachForHold(Instant at, LocalDate day) {
        if (milestone != InstallmentMilestone.AFTER_DELIVERY || dueBasis != null || reachedAt != null
                || status == InstallmentStatus.CANCELLED) {
            return false;
        }
        if (!reach(at, day)) {
            return false;
        }
        this.dueBasis = DueBasis.HOLD_FOR_CUSTOMER;
        return true;
    }

    public SplitRole splitRole() { return splitRole; }
    /** The original a remainder was split from; null for every other installment. */
    public UUID parentInstallmentId() { return parentInstallmentId; }
    public DueBasis dueBasis() { return dueBasis; }
    public boolean isRemainder() { return splitRole == SplitRole.REMAINDER; }
    public boolean isOriginal() { return splitRole == SplitRole.ORIGINAL; }

    /**
     * A fee item rather than a row of the contract's plan: a cancellation fee (15 §4.6 step 18), the address change
     * surcharge (HOP-DONG-API-2 §C3.1), or - on rows written before WF-05 decision Q-19 removed it - the fee of a failed
     * trip. Its money is the fee's alone - no settlement counts it as collected for goods, and it is never refunded -
     * except the surcharge's on a whole cancellation, which counts it as collected
     * ({@link InstallmentMilestone#followsCancellation}).
     */
    public boolean isFeeItem() {
        return milestone.feeItem();
    }

    public boolean reached() { return reachedAt != null; }

    public UUID id() { return id; }
    public UUID contractId() { return contractId; }
    /** The signed plan row it was made from; null for a fee item. */
    public UUID contractInstallmentId() { return contractInstallmentId; }
    public UUID orderId() { return orderId; }
    public UUID customerId() { return customerId; }
    public String contractNumber() { return contractNumber; }
    public String orderNumber() { return orderNumber; }
    public int seq() { return seq; }
    public String name() { return name; }
    public InstallmentMilestone milestone() { return milestone; }
    public UUID deliveryBatchId() { return deliveryBatchId; }
    public Integer deliveryBatchSeq() { return deliveryBatchSeq; }
    public BigDecimal amount() { return amount; }
    public BigDecimal paidAmount() { return paidAmount; }
    public BigDecimal reducedAmount() { return reducedAmount; }
    public String currency() { return currency; }
    public Integer dueDays() { return dueDays; }
    public Instant reachedAt() { return reachedAt; }
    public LocalDate dueDate() { return dueDate; }
    public InstallmentStatus status() { return status; }
    public Instant paidAt() { return paidAt; }
    public Instant cancelledAt() { return cancelledAt; }
    public long version() { return version; }

    /**
     * What the customer writes in the transfer (15 §4.2 step 5: "mã hợp đồng + mã đợt"), e.g.
     * {@code HD-20261108-000007-1 DOT2}: the contract's number and the installment's place in its plan, so the
     * accountant can match the statement line to it. A fee item is {@code ... FEE1}, {@code FEE2}: it has no place in
     * the plan, and must not read as one of its installments.
     */
    public String transferReference() {
        return transferReference(contractNumber, seq, isFeeItem());
    }

    /** {@link #transferReference()} of an installment read as a row, without restoring it. */
    public static String transferReference(String contractNumber, int seq, boolean feeItem) {
        if (seq > LAST_FEE_SEQ) {
            // P8: a remainder reads as its original's place in the plan, "CL" (còn lại) after it.
            return contractNumber + " DOT" + (seq - REMAINDER_SEQ_OFFSET) + "CL";
        }
        return feeItem ? contractNumber + " FEE" + (seq - FIRST_FEE_SEQ + 1) : contractNumber + " DOT" + seq;
    }
}
