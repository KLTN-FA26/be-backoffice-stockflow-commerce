package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.DeliveryFailureReason;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * A shipment the carrier brought back, received on a return receipt, waiting for Sales to decide it (WF-05 fix plan,
 * sections 2 and 3; kltn-docs 09 §4.3, 03 §4.2, 17 §4.8).
 *
 * <p>Why a case and not a status of the order. The goods are printed to the customer's design and are the customer's
 * own SKU: they are sold to nobody else, so a refund is not what follows a failed delivery by default. What follows is
 * a decision under the contract, taken once the goods are back and their condition is known - and until then the
 * order waits ON_HOLD for {@code DELIVERY_FAILED}, where a shipment's outcome used to move it to RETURNED by itself.</p>
 *
 * <pre>
 *   OPEN ─redeliver(mode, fee, cause)─▶ REDELIVERY ─released (alone, or with the next batch), picked, checked,
 *     │                                     │          handed over: the fee item opened when the fee is above 0─▶ REDELIVERED
 *     └─terminate (cause)───────────────────┴─terminate while nothing is picked (the release withdrawn)─▶ CANCELLED
 * </pre>
 *
 * <p>Which receipts open a case Sales decide (WF-05 redelivery spec r2): a return for any reason but LOST or DAMAGED
 * ({@link DeliveryFailureReason#waitsForSalesDecision}) - its units are owed again on the order and the case stays OPEN
 * until Sales terminate (cancel, recording the {@link #decidedCause cause} they found) or deliver again. A LOST or
 * DAMAGED return is the carrier's: the receipt settles its shipment at once and the system closes the case as a record
 * (closure {@code RECORDED_ON_RETURN}, no cause).</p>
 *
 * <p><b>The redelivery fee</b> (redelivery spec PR 2; kltn-docs 17 §4.15 step 64a, D58 (4)) is the price of the trip
 * that carries the goods again, under the contract's failed-delivery clause (R4). Sales must enter it with either
 * {@link RedeliveryMode} - before VAT, whole dong, 0 allowed, never defaulted - and it may be above 0 only when the
 * cause they found is the customer's ({@link DeliveryFailureReason#customerAttributable}): the carrier's word on the
 * shipment ({@link #failureReason}) never decides money. Its VAT is fixed at the decision ({@link Redelivery}); the fee
 * item, owing the fee with VAT, is opened only when the goods are handed over again ({@link #redelivered}): a decision
 * withdrawn before the trip charges nothing. Cases decided before PR 2 keep their old failed-trip fee and
 * {@link #carrierClaim} as stored, and are never invoiced. {@code ck_delivery_failure_case_fee} says it again.</p>
 *
 * <p>Its lines are the returned shipment's: the units of each order line that came back and are owed a delivery
 * again. The cartons are those the receipt listed, with the condition the warehouse noted - a copy for Sales to
 * decide by. Every rule here is stated again by {@code ordering.check_delivery_failure_case} and the table's CHECKs.</p>
 */
public final class DeliveryFailureCase {

    /** Where a case stands. */
    public enum Status {
        /** The goods are back; Sales decide. */
        OPEN,
        /** Sales decided to deliver again: the goods are held for the order, then released, picked and checked. */
        REDELIVERY,
        /**
         * P7a (GT-6): Sales decided to keep the goods until the customer names a day - no deadline; the next decision
         * (deliver again, or terminate) is Sales' when the customer answers. Never a D58 case's.
         */
        AWAITING_CUSTOMER,
        /** The goods were handed over again, on a new shipment. */
        REDELIVERED,
        /** What was not delivered was cancelled. */
        CANCELLED;

        public boolean isClosed() {
            return this == REDELIVERED || this == CANCELLED;
        }
    }

    /** A carton received back, as the return receipt listed it; {@code condition} null when nothing was noted. */
    public record Carton(String lpn, String sku, String lotNumber, int quantity, String condition) {

        /** Q-18: it came back opened and was not put into stock. */
        public boolean restocked() {
            return condition == null || !condition.startsWith("NOT_STOCKED");
        }
    }

    /**
     * On what footing Sales terminated (review item 9, 17 §4.15 step 66): the customer AGREED to cancel what was not
     * delivered, or the company terminated by NOTICE after the customer stayed silent past the contract's days. Recorded
     * so that the rule the owner is deciding for a NOTICE fee can be applied to the cases it concerns; it changes no fee
     * limit today.
     */
    public enum TerminationBasis { AGREED, NOTICE }

    /**
     * Sales' decision to deliver again, as fixed when it was made (redelivery spec PR 2): how, with which batch, and the
     * fee - before VAT, the STANDARD rate of the decision day and its VAT, which the fee item and the e-invoice line
     * later carry unchanged (D34: a rate that moved by then is flagged, never recomputed). Every rule here is stated
     * again by {@code ck_delivery_failure_case_redelivery_decision}.
     *
     * @param travelsWithBatchId the batch the goods ride with - {@link RedeliveryMode#WITH_NEXT_BATCH} only
     * @param feeNet             the fee Sales entered, before VAT, whole dong, 0 or more
     * @param feeTaxRate         the STANDARD VAT rate of the decision day, a percentage
     * @param feeTax             its VAT, whole dong, half up; 0 with a fee of 0
     */
    public record Redelivery(RedeliveryMode mode, UUID travelsWithBatchId, BigDecimal feeNet, BigDecimal feeTaxRate,
                             BigDecimal feeTax) {

        public Redelivery {
            Objects.requireNonNull(mode, "mode");
            if ((mode == RedeliveryMode.WITH_NEXT_BATCH) != (travelsWithBatchId != null)) {
                throw new IllegalArgumentException("Only a redelivery with the next batch names the batch it rides with");
            }
            if (!wholeNotNegative(feeNet) || !wholeNotNegative(feeTax)) {
                throw new IllegalArgumentException("A redelivery fee and its VAT are whole amounts, 0 or more");
            }
            if (feeTaxRate == null || feeTaxRate.signum() < 0 || feeTaxRate.compareTo(BigDecimal.valueOf(100)) > 0) {
                throw new IllegalArgumentException("A VAT rate is a percentage, 0 to 100, not " + feeTaxRate);
            }
            if (feeNet.signum() == 0 && feeTax.signum() != 0) {
                throw new IllegalArgumentException("A redelivery fee of 0 carries no VAT");
            }
        }

        /** The fee with its VAT: what the fee item owes once the trip delivering them again has its outcome. */
        public BigDecimal feeGross() {
            return feeNet.add(feeTax);
        }

        /** Whether anything is charged: a fee of 0 opens no fee item and puts no line on an invoice. */
        public boolean charges() {
            return feeNet.signum() > 0;
        }

        private static boolean wholeNotNegative(BigDecimal amount) {
            return amount != null && amount.signum() >= 0 && amount.stripTrailingZeros().scale() <= 0;
        }
    }

    private final UUID id;
    private final UUID orderId;
    private final UUID shipmentId;
    private final UUID deliveryBatchId;
    /** The return receipt the goods came back on; null while they are on their way back (case opened at the report). */
    private UUID receiptId;
    private String receiptNumber;
    private UUID warehouseId;
    private DeliveryFailureReason failureReason;
    private String failureNote;
    /** When the warehouse confirmed the return receipt: the day the customer's answer period counts from (R3). */
    private Instant goodsBackAt;
    private TerminationBasis terminationBasis;
    private final Map<UUID, Integer> units;
    private final List<Carton> cartons;
    private final Instant openedAt;
    private Status status;
    private UUID decidedBy;
    private Instant decidedAt;
    private String decisionNote;
    private BigDecimal failedTripFee;
    private UUID feeInstallmentId;
    private boolean carrierClaim;
    private Instant releasedAt;
    private UUID releasedBy;
    private UUID redeliveryShipmentId;
    private Instant redeliveredAt;
    private Instant closedAt;
    private UUID closedBy;
    /**
     * What Sales found had really happened, recorded when they decided (WF-05 redelivery spec r2): one of the six
     * reasons, OTHER meaning "not the customer's, see the note". Null while OPEN, on the system's own closure of a
     * carrier-path return, and on cases decided before it was recorded. Never changes {@link #failureReason}, which is
     * the carrier's or the warehouse's word and chose the path at the receipt.
     */
    private DeliveryFailureReason decidedCause;
    /** Sales' decision to deliver again (redelivery spec PR 2); null while OPEN, on a termination, and before PR 2. */
    private Redelivery redelivery;
    /**
     * Review money M4: when the fee of a redelivery that did not arrive through the carrier's fault (LOST, DAMAGED, or
     * any cause not the customer's) was dropped - never charged, never invoiced. Null otherwise.
     */
    private Instant redeliveryFeeCancelledAt;
    /** Round 3: where the redelivery fee stands from the handover on; null without a fee above 0 handed over. */
    private FeeState feeState;
    /** What was paid on the fee item cancelled since and not refunded yet - owed back to the customer. */
    private BigDecimal feeRefundOwed = BigDecimal.ZERO;
    /** Round 4: the fee item cancelled when the fee last left CHARGED - a record of it. */
    private UUID cancelledFeeItemId;
    /** Round 4: why the last decision to deliver again was withdrawn, and when; null when none was. */
    private WithdrawnReason withdrawnReason;
    private Instant withdrawnAt;
    /** Round 6 m6-1: when the warehouse last missed these goods' ride; null when it never did. */
    private Instant lastMissedRideAt;

    /**
     * P7a: a case opened since the failure-case rewrite answers to the GT rules ({@code legacy} false); one written
     * before (the D58 design) is read only - never reopened, never decided again (17 §4.6 step 20).
     */
    private boolean legacy = true;
    /** P7a (GT-1): whose fault Sales found it was - the decision in force's; null while undecided. */
    private DeliveryFailureDecision.FaultGroup faultGroup;
    /** P7a (GT-4): the day of the first failure, and the end of the customer's answer period - never reset. */
    private java.time.LocalDate firstFailedOn;
    private java.time.LocalDate replyDueOn;
    /** P7a: why a GT case closed. */
    private ClosedReason closedReason;
    /**
     * P7a (GT-30): the shipment whose failure the case answers now - the one it opened for, or the redelivery that
     * failed again. Its goods coming back are what a redelivery waits for.
     */
    private UUID failedShipmentId;
    /** P7a: every decision Sales recorded on it, oldest first. */
    private List<DeliveryFailureDecision> decisions = List.of();

    /** Why a GT case closed (P1a D1). */
    public enum ClosedReason {
        /** The goods delivered again arrived (DELIVERED, or DELIVERED_WITH_EXCEPTIONS - a shortfall is a card). */
        REDELIVERED,
        /** What was not delivered was terminated, by this case's decision or with the rest of the order. */
        TERMINATED,
        /** The failure was corrected away (09 §5.1): nothing failed, nothing to decide. */
        OUTCOME_CORRECTED
    }

    /** Round 4: why a decision to deliver again was withdrawn. */
    public enum WithdrawnReason {
        /** Sales withdrew it before its release. */
        SALES,
        /** Its batch left without the goods riding with it (R4-1): no trip of their own at the ride-along fee. */
        MISSED_RIDE
    }
    private final long version;

    /** Restores one as stored, decided before the cause was recorded. */
    public DeliveryFailureCase(UUID id, UUID orderId, UUID shipmentId, UUID deliveryBatchId, UUID receiptId,
                               String receiptNumber, UUID warehouseId, DeliveryFailureReason failureReason,
                               String failureNote, Map<UUID, Integer> units, List<Carton> cartons, Instant openedAt,
                               Status status, UUID decidedBy, Instant decidedAt, String decisionNote,
                               BigDecimal failedTripFee, UUID feeInstallmentId, boolean carrierClaim, Instant releasedAt,
                               UUID releasedBy, UUID redeliveryShipmentId, Instant redeliveredAt, Instant closedAt,
                               UUID closedBy, long version) {
        this(id, orderId, shipmentId, deliveryBatchId, receiptId, receiptNumber, warehouseId, failureReason,
                failureNote, units, cartons, openedAt, status, decidedBy, decidedAt, decisionNote, failedTripFee,
                feeInstallmentId, carrierClaim, releasedAt, releasedBy, redeliveryShipmentId, redeliveredAt, closedAt,
                closedBy, null, version);
    }

    /** Restores one as stored, decided before a redelivery recorded its mode and fee. */
    public DeliveryFailureCase(UUID id, UUID orderId, UUID shipmentId, UUID deliveryBatchId, UUID receiptId,
                               String receiptNumber, UUID warehouseId, DeliveryFailureReason failureReason,
                               String failureNote, Map<UUID, Integer> units, List<Carton> cartons, Instant openedAt,
                               Status status, UUID decidedBy, Instant decidedAt, String decisionNote,
                               BigDecimal failedTripFee, UUID feeInstallmentId, boolean carrierClaim, Instant releasedAt,
                               UUID releasedBy, UUID redeliveryShipmentId, Instant redeliveredAt, Instant closedAt,
                               UUID closedBy, DeliveryFailureReason decidedCause, long version) {
        this(id, orderId, shipmentId, deliveryBatchId, receiptId, receiptNumber, warehouseId, failureReason,
                failureNote, units, cartons, openedAt, status, decidedBy, decidedAt, decisionNote, failedTripFee,
                feeInstallmentId, carrierClaim, releasedAt, releasedBy, redeliveryShipmentId, redeliveredAt, closedAt,
                closedBy, decidedCause, null, version);
    }

    /** Restores one as stored. */
    public DeliveryFailureCase(UUID id, UUID orderId, UUID shipmentId, UUID deliveryBatchId, UUID receiptId,
                               String receiptNumber, UUID warehouseId, DeliveryFailureReason failureReason,
                               String failureNote, Map<UUID, Integer> units, List<Carton> cartons, Instant openedAt,
                               Status status, UUID decidedBy, Instant decidedAt, String decisionNote,
                               BigDecimal failedTripFee, UUID feeInstallmentId, boolean carrierClaim, Instant releasedAt,
                               UUID releasedBy, UUID redeliveryShipmentId, Instant redeliveredAt, Instant closedAt,
                               UUID closedBy, DeliveryFailureReason decidedCause, Redelivery redelivery,
                               long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.orderId = Objects.requireNonNull(orderId, "orderId");
        this.shipmentId = Objects.requireNonNull(shipmentId, "shipmentId");
        this.deliveryBatchId = deliveryBatchId;
        if ((receiptId == null) != (receiptNumber == null)) {
            throw new IllegalArgumentException("A case names its return receipt by id and number, or neither");
        }
        this.receiptId = receiptId;
        this.receiptNumber = receiptNumber;
        this.warehouseId = Objects.requireNonNull(warehouseId, "warehouseId");
        this.failureReason = Objects.requireNonNull(failureReason, "failureReason");
        this.failureNote = failureNote;
        this.units = Map.copyOf(units);
        this.cartons = List.copyOf(cartons);
        this.openedAt = Objects.requireNonNull(openedAt, "openedAt");
        this.status = Objects.requireNonNull(status, "status");
        this.decidedBy = decidedBy;
        this.decidedAt = decidedAt;
        this.decisionNote = decisionNote;
        this.failedTripFee = failedTripFee;
        this.feeInstallmentId = feeInstallmentId;
        this.carrierClaim = carrierClaim;
        this.releasedAt = releasedAt;
        this.releasedBy = releasedBy;
        this.redeliveryShipmentId = redeliveryShipmentId;
        this.redeliveredAt = redeliveredAt;
        this.closedAt = closedAt;
        this.closedBy = closedBy;
        this.decidedCause = decidedCause;
        this.redelivery = redelivery;
        this.version = version;
        if (this.units.isEmpty() || this.units.values().stream().anyMatch(u -> u == null || u <= 0)) {
            throw new IllegalArgumentException("A delivery failure case is about the units of a returned shipment");
        }
    }

    /**
     * The case a confirmed return receipt opens for the shipment it was against (03 §4.2 step 12): OPEN, with the
     * shipment's lines and failure reason and the cartons that came back.
     *
     * @param units the returned shipment's units per order line
     */
    public static DeliveryFailureCase open(UUID id, UUID orderId, UUID shipmentId, UUID deliveryBatchId, UUID receiptId,
                                           String receiptNumber, UUID warehouseId, DeliveryFailureReason failureReason,
                                           String failureNote, Map<UUID, Integer> units, List<Carton> cartons,
                                           Instant at) {
        DeliveryFailureCase opened = new DeliveryFailureCase(id, orderId, shipmentId, deliveryBatchId,
                Objects.requireNonNull(receiptId, "receiptId"), Objects.requireNonNull(receiptNumber, "receiptNumber"),
                warehouseId, failureReason, failureNote, units, cartons, at, Status.OPEN, null, null, null, null, null,
                false, null, null, null, null, null, null, 0L);
        opened.goodsBackAt = at;
        return opened;
    }

    /**
     * 17 §4.15 step 62, §5.7: the case the carrier's report opens for a shipment brought back for a reason Sales decide
     * - OPEN at once, so Sales see it and may decide while the goods are on their way back, and the next batch waits.
     * Its receipt, warehouse confirmation and cartons follow at the return receipt ({@link #attachReceipt}).
     *
     * @param warehouseId the order's shipping warehouse, where the goods come back to (17 BR-18)
     */
    public static DeliveryFailureCase openAtReport(UUID id, UUID orderId, UUID shipmentId, UUID deliveryBatchId,
                                                   UUID warehouseId, DeliveryFailureReason failureReason,
                                                   String failureNote, Map<UUID, Integer> units, Instant at) {
        return new DeliveryFailureCase(id, orderId, shipmentId, deliveryBatchId, null, null, warehouseId,
                failureReason, failureNote, units, List.of(), at, Status.OPEN, null, null, null, null, null, false,
                null, null, null, null, null, null, null, 0L);
    }

    /**
     * P7a (17 §4.15 step 62, §5.7; GT-2, GT-4): the case a shipment's failure opens at once - recorded by the driver,
     * on their behalf, or by a correction - OPEN, before the goods are back, so Sales decide while they come back and
     * nothing later is released meanwhile. The answer period runs from {@code firstFailedOn} to {@code replyDueOn}.
     */
    public static DeliveryFailureCase openOnFailure(UUID id, UUID orderId, UUID shipmentId, UUID deliveryBatchId,
                                                    UUID warehouseId, DeliveryFailureReason failureReason,
                                                    String failureNote, Map<UUID, Integer> units, Instant at,
                                                    java.time.LocalDate firstFailedOn,
                                                    java.time.LocalDate replyDueOn) {
        DeliveryFailureCase opened = openAtReport(id, orderId, shipmentId, deliveryBatchId, warehouseId, failureReason,
                failureNote, units, at);
        if (replyDueOn.isBefore(firstFailedOn)) {
            throw new IllegalArgumentException("An answer period ends on or after the failure");
        }
        opened.legacy = false;
        opened.firstFailedOn = Objects.requireNonNull(firstFailedOn, "firstFailedOn");
        opened.replyDueOn = Objects.requireNonNull(replyDueOn, "replyDueOn");
        opened.failedShipmentId = shipmentId;
        return opened;
    }

    /** Rehydration of what a GT case adds (P7a); a legacy case is restored without it. */
    public DeliveryFailureCase restoreGt(DeliveryFailureDecision.FaultGroup faultGroup, java.time.LocalDate firstFailedOn,
                                         java.time.LocalDate replyDueOn, ClosedReason closedReason,
                                         UUID failedShipmentId, List<DeliveryFailureDecision> decisions) {
        this.legacy = false;
        this.faultGroup = faultGroup;
        this.firstFailedOn = firstFailedOn;
        this.replyDueOn = replyDueOn;
        this.closedReason = closedReason;
        this.failedShipmentId = failedShipmentId;
        this.decisions = decisions == null ? List.of() : List.copyOf(decisions);
        return this;
    }

    /** Rehydration of the redelivery fee's state, when it was dropped, and the refund it owes. */
    public DeliveryFailureCase restoreFee(FeeState state, Instant cancelledAt, BigDecimal refundOwed,
                                          UUID cancelledItemId) {
        this.feeState = state;
        this.redeliveryFeeCancelledAt = cancelledAt;
        this.feeRefundOwed = refundOwed == null ? BigDecimal.ZERO : refundOwed;
        this.cancelledFeeItemId = cancelledItemId;
        return this;
    }

    /** Rehydration of the last withdrawal of a decision to deliver again, and of the last missed ride. */
    public DeliveryFailureCase restoreWithdrawal(WithdrawnReason reason, Instant at, Instant lastMissedRideAt) {
        this.withdrawnReason = reason;
        this.withdrawnAt = at;
        this.lastMissedRideAt = lastMissedRideAt;
        return this;
    }

    /**
     * WF-05 redelivery review round 3 (owner): where a redelivery fee above 0 stands from its handover on, re-evaluated
     * from the facts of its trip every time they change ({@link TripFee#decide}) - never by a decision or a withdrawal.
     */
    public enum FeeState {
        /** The trip's outcome, or the final cause on its follow-up case, is not known yet: nothing owed. */
        PENDING,
        /** Owed on a FAILED_TRIP_FEE item in force: the goods were delivered, or the trip failed through the customer. */
        CHARGED,
        /** Not owed: LOST, DAMAGED, a cause not the customer's, or the order closed while it was pending. */
        DROPPED
    }

    /** Rehydration of when the goods were received back, and on what footing Sales terminated. */
    public DeliveryFailureCase restoreReceiptAndBasis(Instant goodsBack, TerminationBasis basis) {
        this.goodsBackAt = goodsBack;
        this.terminationBasis = basis;
        return this;
    }

    /** Whether the goods are still on their way back: opened at the report, no receipt yet. */
    public boolean awaitingReceipt() {
        return receiptId == null;
    }

    /**
     * The goods of a case opened at the report were received back (17 §4.15 step 63): its receipt, the warehouse they
     * came back to and the moment it was confirmed are recorded once - whatever Sales decided meanwhile; a case
     * terminated before the receipt only books the goods in. {@code check_delivery_failure_case} says it again.
     */
    public void attachReceipt(UUID receipt, String number, UUID warehouse, Instant at) {
        if (receiptId != null) {
            throw new IllegalStateException("Delivery failure case " + id + " has its return receipt already");
        }
        this.receiptId = Objects.requireNonNull(receipt, "receipt");
        this.receiptNumber = Objects.requireNonNull(number, "number");
        this.warehouseId = Objects.requireNonNull(warehouse, "warehouse");
        this.goodsBackAt = Objects.requireNonNull(at, "at");
    }

    /**
     * The warehouse manager corrected the reason of the shipment it is about while the goods are on their way back -
     * within the waiting reasons only (OrderShipment refuses a move across LOST / DAMAGED): the case keeps the
     * shipment's word. Fixed from the receipt on.
     */
    public void followShipmentReason(DeliveryFailureReason reason, String note) {
        if (!awaitingReceipt() || status != Status.OPEN) {
            throw new IllegalStateException("Delivery failure case " + id + ": its reason is fixed");
        }
        this.failureReason = Objects.requireNonNull(reason, "reason");
        this.failureNote = note;
    }

    /**
     * Whether the customer pays for the trip that failed (deprecated on the API in favour of the decided cause). Once
     * Sales decided, it is their cause ({@link #chargeable()}); before that, and on a case decided before the cause
     * was recorded, the rule the old flow charged by: the shipment's reason REFUSED or WRONG_ADDRESS.
     */
    public boolean customerPaysFailedTrip() {
        return decidedCause != null ? chargeable()
                : failureReason == DeliveryFailureReason.REFUSED || failureReason == DeliveryFailureReason.WRONG_ADDRESS;
    }

    /**
     * Whether a redelivery fee above 0 may be charged (redelivery spec r2, G10; 17 §4.15 step 64a): the cause Sales
     * found is the customer's - absent, refused, wrong address. The shipment's {@link #failureReason} is the carrier's
     * word and only chose the path at the receipt.
     */
    public boolean chargeable() {
        return decidedCause != null && decidedCause.customerAttributable();
    }

    /**
     * Sales decide to deliver the goods again (redelivery spec R2a / R2b; 17 §4.15 step 64): OPEN → REDELIVERY, with the
     * cause they found and the fee they entered. Nothing is charged here: the fee item is opened when the trip handed
     * over again has its outcome ({@link #chargeRedeliveryFee}; review lifecycle m1, owner decision 6c).
     *
     * <p>The contract's failed-delivery clause (A6) is the caller's to check - it is the contract's fact, not the
     * case's - and so is that the batch a {@link RedeliveryMode#WITH_NEXT_BATCH} rides with is the next unreleased
     * one.</p>
     *
     * @throws BusinessException {@code DELIVERY_FAILURE_INVALID_TRANSITION} for a case not OPEN; {@code VALIDATION_FAILED}
     *         without a cause (field {@code cause}), for a fee above 0 with a cause that is not the customer's (field
     *         {@code redeliveryFee}), for a blank note, or for a redelivery with the next batch of a shipment that
     *         carried no batch
     */
    public void redeliver(Redelivery terms, DeliveryFailureReason cause, String note, UUID by, Instant at) {
        Objects.requireNonNull(terms, "terms");
        requireStatus(Status.OPEN, "be delivered again");
        if (cause == null) {
            throw fieldError("cause", "Deciding a delivery failure case records the cause Sales found", "NotNull");
        }
        requireNote(note);
        if (terms.charges() && !cause.customerAttributable()) {
            throw fieldError("redeliveryFee", ("A redelivery is charged only when the customer made the delivery fail; "
                    + "the cause found is %s").formatted(cause), "CustomerCause");
        }
        if (terms.mode() == RedeliveryMode.WITH_NEXT_BATCH && deliveryBatchId == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("The shipment of receipt %s carried no delivery "
                    + "batch; it is delivered again on a trip of its own").formatted(receiptNumber));
        }
        if (terms.travelsWithBatchId() != null && terms.travelsWithBatchId().equals(deliveryBatchId)) {
            throw new IllegalArgumentException("A redelivery rides with a later batch than its own");
        }
        this.status = Status.REDELIVERY;
        this.decidedBy = Objects.requireNonNull(by, "by");
        this.decidedAt = Objects.requireNonNull(at, "at");
        this.decisionNote = note.strip();
        this.decidedCause = cause;
        this.redelivery = terms;
        this.carrierClaim = false;
    }

    // ------------------------------------------------------------------ GT (P7a)

    /** Whether it is a case of the D58 design, read only (P7a). */
    public boolean legacy() { return legacy; }
    public DeliveryFailureDecision.FaultGroup faultGroup() { return faultGroup; }
    public java.time.LocalDate firstFailedOn() { return firstFailedOn; }
    public java.time.LocalDate replyDueOn() { return replyDueOn; }
    public ClosedReason closedReason() { return closedReason; }
    public List<DeliveryFailureDecision> decisions() { return decisions; }

    /**
     * The shipment whose units the case decides now: a D58 case's own; a GT case's failed shipment - the redelivery that
     * failed again after GT-30.
     */
    public UUID failedShipmentId() {
        return legacy || failedShipmentId == null ? shipmentId : failedShipmentId;
    }

    /** Whether the goods of the shipment that failed are back in the warehouse (contract {@code goodsBack}). */
    public boolean goodsBack() {
        return receiptId != null;
    }

    /** Whether Sales owe it a decision: a GT case OPEN, or waiting for the customer (no deadline, still undecided). */
    public boolean undecided() {
        return !legacy && (status == Status.OPEN || status == Status.AWAITING_CUSTOMER);
    }

    /** GT-4: OPEN past the answer period. A case waiting for the customer has no deadline (GT-6). */
    public boolean overdue(java.time.LocalDate today) {
        return !legacy && status == Status.OPEN && replyDueOn != null && today.isAfter(replyDueOn);
    }

    /** The decision in force: the latest not withdrawn; empty when none (undecided, or after GT-30). */
    public java.util.Optional<DeliveryFailureDecision> decisionInForce() {
        if (status != Status.REDELIVERY && status != Status.AWAITING_CUSTOMER && status != Status.REDELIVERED) {
            return java.util.Optional.empty();
        }
        for (int i = decisions.size() - 1; i >= 0; i--) {
            if (decisions.get(i).inForce()) {
                return java.util.Optional.of(decisions.get(i));
            }
        }
        return java.util.Optional.empty();
    }

    /**
     * The redelivery fee the customer owes on a GT case, as the customer reads it (owner decision 18/12/2026): the latest
     * redelivery decision's, once the Accountant entered it above 0, unless Sales' withdrawal cancelled it (GT-44; a
     * fee kept through a missed ride still counts). Empty before the entry, for a fee of 0, and on a legacy case - whose
     * fee is its own {@link #redelivery()} terms.
     */
    public java.util.Optional<DeliveryFailureDecision> owedRedeliveryFee() {
        if (legacy) {
            return java.util.Optional.empty();
        }
        return decisions.stream().filter(d -> d.kind().redelivers()).reduce((first, second) -> second)
                .filter(d -> d.feeEnteredAt() != null && d.charged() && !d.feeCancelled());
    }

    /** The number the next decision takes. */
    public int nextDecisionSeq() {
        return decisions.size() + 1;
    }

    private void requireGt(String what) {
        if (legacy) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION, ("Delivery failure case %s is of "
                    + "the earlier design and is read only; it cannot %s").formatted(id, what));
        }
    }

    private void requireUndecided(String what) {
        requireGt(what);
        if (status != Status.OPEN && status != Status.AWAITING_CUSTOMER) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION, ("Delivery failure case %s is %s; "
                    + "only a case waiting for Sales or for the customer can %s").formatted(id, status, what));
        }
    }

    /**
     * Sales decide to deliver the goods again (17 §4.15 step 64 (1)-(3), GT-3, GT-5): OPEN or AWAITING_CUSTOMER →
     * REDELIVERY, the decision appended. Nothing is charged here: for the customer's fault under the clause the decision
     * expects a fee the Accountant enters later ({@link #enterFee}, owner decision 18/12/2026), due from that entry (15
     * BR-35). The warehouse carries it out as a D58 redelivery: released alone or with the next batch, picked, checked,
     * handed over on a new shipment.
     */
    public void decideRedelivery(DeliveryFailureDecision decision, Redelivery terms) {
        requireUndecided("be delivered again");
        Objects.requireNonNull(terms, "terms");
        if (!decision.kind().redelivers() || decision.kind().mode() != terms.mode()) {
            throw new IllegalArgumentException("A redelivery is carried out as decided");
        }
        DeliveryFailureDecision.requireAllowed(decision.kind(), decision.faultGroup(), goodsBack(),
                terms.travelsWithBatchId() != null);
        if (terms.mode() == RedeliveryMode.WITH_NEXT_BATCH && (deliveryBatchId == null
                || terms.travelsWithBatchId().equals(deliveryBatchId))) {
            throw new IllegalArgumentException("A redelivery rides with a later batch than its own");
        }
        append(decision);
        this.status = Status.REDELIVERY;
        this.redelivery = terms;
    }

    /**
     * Sales decide to keep the goods for the customer (GT-6): AWAITING_CUSTOMER, no deadline. The goods - back, or
     * coming back - stay held for the order.
     */
    public void decideHold(DeliveryFailureDecision decision) {
        requireUndecided("wait for the customer");
        if (decision.kind() != DeliveryFailureDecision.Kind.HOLD_FOR_CUSTOMER) {
            throw new IllegalArgumentException("Not a hold");
        }
        DeliveryFailureDecision.requireAllowed(decision.kind(), decision.faultGroup(), goodsBack(), false);
        append(decision);
        this.status = Status.AWAITING_CUSTOMER;
        this.redelivery = null;
    }

    /**
     * Sales terminate (GT-7): the decision is recorded; the case closes with the rest of the order
     * ({@link #cancel(String, DeliveryFailureReason, TerminationBasis, UUID, Instant)}), in the same transaction.
     */
    public void recordTermination(DeliveryFailureDecision decision) {
        requireUndecided("be terminated");
        if (decision.kind() != DeliveryFailureDecision.Kind.TERMINATE || decision.terminationBasis() == null) {
            throw new IllegalArgumentException("Not a termination");
        }
        DeliveryFailureDecision.requireAllowed(decision.kind(), decision.faultGroup(), goodsBack(), false);
        if (decision.terminationBasis() == TerminationBasis.NOTICE
                && !decision.decidedAt().atZone(com.stockflow.common.domain.BusinessCalendar.ZONE).toLocalDate().isAfter(replyDueOn)) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_NOTICE_TOO_EARLY, ("The customer may answer until "
                    + "%s; terminate by notice after that, or as agreed with them").formatted(replyDueOn));
        }
        // The decision is written before the case (tg_delivery_failure_decision reads the case as GT, not closed).
        this.decisions = append(decisions, decision);
        this.faultGroup = decision.faultGroup();
    }

    private void append(DeliveryFailureDecision decision) {
        if (decision.seq() != nextDecisionSeq()) {
            throw new IllegalArgumentException("Decision " + decision.seq() + " is not the next of case " + id);
        }
        this.decisions = append(decisions, decision);
        this.faultGroup = decision.faultGroup();
        this.decidedBy = decision.decidedBy();
        this.decidedAt = decision.decidedAt();
        this.decisionNote = decision.basisNote().strip();
    }

    private static List<DeliveryFailureDecision> append(List<DeliveryFailureDecision> to, DeliveryFailureDecision one) {
        List<DeliveryFailureDecision> all = new java.util.ArrayList<>(to);
        all.add(one);
        return List.copyOf(all);
    }

    /**
     * Sales withdraw the decision in force (17 §5.7): a redelivery only before the warehouse released it
     * ({@code DELIVERY_FAILURE_ALREADY_RELEASED}), a hold at any time. The case is OPEN again; a fee the Accountant
     * entered is cancelled by the caller (GT-44, {@code RedeliveryFees.cancelWithdrawn}), one not entered yet is never
     * entered.
     *
     * @return the decision as withdrawn
     */
    public DeliveryFailureDecision withdrawDecision(UUID decisionId, String reason, UUID by, Instant at) {
        requireGt("have a decision withdrawn");
        DeliveryFailureDecision inForce = decisionInForce().filter(d -> d.id().equals(decisionId))
                .orElseThrow(() -> new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION, ("Decision %s "
                        + "is not the one in force on delivery failure case %s").formatted(decisionId, id)));
        if (status == Status.REDELIVERED || inForce.redeliveryShipmentId() != null || releasedAt != null) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_ALREADY_RELEASED, ("Decision %d of delivery failure "
                    + "case %s was released to the warehouse already").formatted(inForce.seq(), id));
        }
        if (reason == null || reason.isBlank() || reason.strip().length() > 1000) {
            throw fieldError("reason", "Withdrawing a decision says why, in at most 1000 characters", "NotBlank");
        }
        DeliveryFailureDecision withdrawn = inForce.withdrawn(reason.strip(), by, at);
        List<DeliveryFailureDecision> all = new java.util.ArrayList<>(decisions);
        all.set(all.indexOf(inForce), withdrawn);
        this.decisions = List.copyOf(all);
        this.status = Status.OPEN;
        this.decidedBy = null;
        this.decidedAt = null;
        this.decisionNote = null;
        this.redelivery = null;
        this.withdrawnReason = WithdrawnReason.SALES;
        this.withdrawnAt = at;
        return withdrawn;
    }

    /**
     * The Accountant entered the redelivery fee of decision {@code decisionId} (owner decision 18/12/2026): once, on a
     * decision in force that expects one, whatever the case has come to since - released, handed over, delivered or
     * failed again: the trip was the customer's to pay for. Nothing on the case itself moves.
     *
     * @throws BusinessException {@code NOT_FOUND} (no such decision on this case), and what
     *         {@link DeliveryFailureDecision#requireFeeOpen} refuses
     */
    public DeliveryFailureDecision enterFee(UUID decisionId, java.math.BigDecimal net, java.math.BigDecimal rate,
                                            java.math.BigDecimal tax, UUID item, UUID by, Instant at) {
        requireGt("take a redelivery fee");
        DeliveryFailureDecision decision = decisions.stream().filter(d -> d.id().equals(decisionId)).findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, ("No decision %s on delivery failure case "
                        + "%s").formatted(decisionId, id)));
        DeliveryFailureDecision entered = decision.feeEntered(net, rate, tax, item, by, at);
        List<DeliveryFailureDecision> all = new java.util.ArrayList<>(decisions);
        all.set(all.indexOf(decision), entered);
        this.decisions = List.copyOf(all);
        return entered;
    }

    /**
     * The goods delivered again left on {@code shipment} (handover): the decision is carried out; the case stays
     * REDELIVERY until that shipment's delivery result is known (GT-30).
     */
    public DeliveryFailureDecision handedOverAgain(UUID shipment) {
        requireGt("be handed over again");
        if (!released() || redeliveryShipmentId != null) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION, ("Delivery failure case %s is %s:"
                    + " only a released redelivery is handed over").formatted(id, status));
        }
        if (shipmentId.equals(shipment) || failedShipmentId().equals(shipment)) {
            throw new IllegalArgumentException("A redelivery is a new shipment");
        }
        DeliveryFailureDecision inForce = decisionInForce().orElseThrow(() ->
                new IllegalStateException("Delivery failure case " + id + " has no decision in force"));
        DeliveryFailureDecision carried = inForce.carriedBy(shipment);
        List<DeliveryFailureDecision> all = new java.util.ArrayList<>(decisions);
        all.set(all.indexOf(inForce), carried);
        this.decisions = List.copyOf(all);
        this.redeliveryShipmentId = shipment;
        return carried;
    }

    /**
     * BR-56 (one shipment per vehicle): the goods delivered again were split over several vehicles of the plan at its
     * confirmation, and {@code shipment} is a further part of them leaving after the first. The decision was carried
     * out by the first part's handover - the case names that shipment and waits for its result - so a later part
     * changes nothing on the case (it is a shipment of the same order and batch; should it fail, it opens a case of
     * its own as any failed shipment does).
     */
    public boolean carriedOnAnotherVehicle(UUID shipment) {
        return !legacy && released() && redeliveryShipmentId != null && !redeliveryShipmentId.equals(shipment);
    }

    /** The shipment carrying the goods again was delivered - in full or with exceptions: REDELIVERED, closed. */
    public void redeliveryArrived(UUID by, Instant at) {
        requireGt("be redelivered");
        if (status != Status.REDELIVERY || redeliveryShipmentId == null) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION, ("Delivery failure case %s is %s;"
                    + " only goods handed over again arrive").formatted(id, status));
        }
        this.status = Status.REDELIVERED;
        this.closedReason = ClosedReason.REDELIVERED;
        this.redeliveredAt = Objects.requireNonNull(at, "at");
        this.closedAt = at;
        this.closedBy = by;
    }

    /**
     * GT-30: the shipment carrying the goods again failed too - the same case is OPEN again, about that shipment, for a
     * new decision; the answer period is not reset, and the goods are awaited again on that shipment's receipt.
     */
    public void redeliveryFailedAgain(DeliveryFailureReason reason, String note) {
        requireGt("be reopened");
        if (status != Status.REDELIVERY || redeliveryShipmentId == null) {
            throw new IllegalStateException("Delivery failure case " + id + " has no redelivery on its way");
        }
        this.failedShipmentId = redeliveryShipmentId;
        this.redeliveryShipmentId = null;
        this.status = Status.OPEN;
        this.failureReason = reason == null ? DeliveryFailureReason.OTHER : reason;
        this.failureNote = note;
        this.receiptId = null;
        this.receiptNumber = null;
        this.goodsBackAt = null;
        this.releasedAt = null;
        this.releasedBy = null;
        this.redelivery = null;
        this.decidedBy = null;
        this.decidedAt = null;
        this.decisionNote = null;
    }

    /**
     * The failure it opened for was corrected away (09 §5.1, P6) before anything was carried out: CANCELLED, closure
     * OUTCOME_CORRECTED - nothing failed, nothing to decide.
     */
    public void closeAsCorrected(String note, UUID by, Instant at) {
        requireGt("be closed as corrected");
        if (status != Status.OPEN && status != Status.AWAITING_CUSTOMER) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION, ("Delivery failure case %s is %s:"
                    + " a decision carried out stands; correct the delivery after it").formatted(id, status));
        }
        close(note, by, at);
        this.closedReason = ClosedReason.OUTCOME_CORRECTED;
    }

    /** The goods of the shipment that failed came back again (GT-30): its receipt is recorded once per failure. */
    public boolean awaitsReceiptOf(UUID shipment) {
        return !legacy && receiptId == null && failedShipmentId().equals(shipment);
    }

    private static BusinessException fieldError(String field, String message, String code) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, message,
                List.of(new com.stockflow.common.api.FieldError(field, message, code)));
    }

    /** Whether it waits to be released to the warehouse: decided to deliver again, not released yet. */
    public boolean awaitingRelease() {
        return status == Status.REDELIVERY && releasedAt == null;
    }

    /** Whether its goods are with the warehouse to be picked and handed over again. */
    public boolean released() {
        return status == Status.REDELIVERY && releasedAt != null;
    }

    /** Whether it still wants the goods that came back held for its order: not decided yet, or to be delivered again. */
    public boolean wantsGoodsHeld() {
        return status == Status.OPEN || status == Status.AWAITING_CUSTOMER || awaitingRelease();
    }

    /** The warehouse manager released the redelivery to the warehouse, every unit of it held there. */
    public void release(UUID by, Instant at) {
        if (!awaitingRelease()) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION, ("Delivery failure case of "
                    + "receipt %s is %s%s: only a redelivery not yet released is released").formatted(receiptNumber,
                    status, releasedAt == null ? "" : ", released"));
        }
        this.releasedAt = Objects.requireNonNull(at, "at");
        this.releasedBy = Objects.requireNonNull(by, "by");
    }

    /**
     * The goods were handed over again on {@code shipment}: REDELIVERY → REDELIVERED. Nothing is charged here: a fee
     * above 0 is PENDING until the facts of the trip settle it ({@link TripFee}).
     */
    public void redelivered(UUID shipment, UUID by, Instant at) {
        if (!released()) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION, ("Delivery failure case of "
                    + "receipt %s is %s: only a released redelivery is handed over").formatted(receiptNumber, status));
        }
        if (shipmentId.equals(Objects.requireNonNull(shipment, "shipment"))) {
            throw new IllegalArgumentException("A redelivery is a new shipment");
        }
        this.status = Status.REDELIVERED;
        this.redeliveryShipmentId = shipment;
        this.redeliveredAt = Objects.requireNonNull(at, "at");
        this.closedAt = at;
        this.closedBy = by;
        if (redelivery != null && redelivery.charges()) {
            this.feeState = FeeState.PENDING;
        }
    }

    /** Where the redelivery fee stands; null without a fee above 0 handed over (or decided before PR 2). */
    public FeeState feeState() {
        return feeState;
    }

    /** Whether the fee waits for the facts of its trip. */
    public boolean redeliveryFeePending() {
        return feeState == FeeState.PENDING;
    }

    /** Whether a redelivery fee is owed on an item in force. */
    public boolean redeliveryFeeCharged() {
        return feeState == FeeState.CHARGED;
    }

    /**
     * What was paid on the fee item cancelled since and not refunded yet, owed back to the customer. Not part of the
     * order's refund ({@code GET /api/v1/refunds}): Accounting refunds it by hand from the worklist
     * {@code GET /api/v1/orders/delivery-failures/refunds-owed} and records it there ({@link #recordFeeRefund}). A fee
     * charged again opens a new item and never credits this money (round 5, owner: no netting).
     */
    public BigDecimal feeRefundOwed() {
        return feeRefundOwed;
    }

    /**
     * The facts make the fee due: {@code feeGross} - the fee with the VAT fixed at the decision - owed on
     * {@code feeInstallmentId}, opened in the same transaction. From PENDING or DROPPED (a delivery corrected back).
     *
     * @throws IllegalStateException when charged already; IllegalArgumentException for another figure
     */
    public void chargeRedeliveryFee(BigDecimal feeGross, UUID feeInstallmentId) {
        if (feeState == null || feeState == FeeState.CHARGED) {
            throw new IllegalStateException("Delivery failure case of receipt " + receiptNumber
                    + ": no redelivery fee to charge");
        }
        if (feeGross == null || feeGross.compareTo(redelivery.feeGross()) != 0) {
            throw new IllegalArgumentException("Delivery failure case of receipt " + receiptNumber
                    + ": the fee item carries the fee with the VAT fixed at the decision");
        }
        this.feeState = FeeState.CHARGED;
        this.failedTripFee = feeGross;
        this.feeInstallmentId = Objects.requireNonNull(feeInstallmentId, "feeInstallmentId");
        this.redeliveryFeeCancelledAt = null;
    }

    /**
     * The facts no longer make the fee due, or not yet: to {@code to} (PENDING or DROPPED). A charge in force is undone -
     * its item was cancelled by payment in the same transaction, and what had been paid on it ({@code paidOnItem}) is
     * owed back to the customer.
     */
    public void unchargeRedeliveryFee(FeeState to, BigDecimal paidOnItem, Instant at) {
        if (feeState == null || to == FeeState.CHARGED || to == null) {
            throw new IllegalStateException("Delivery failure case of receipt " + receiptNumber
                    + ": no redelivery fee to move to " + to);
        }
        if (feeState == FeeState.CHARGED) {
            this.feeRefundOwed = feeRefundOwed.add(paidOnItem == null ? BigDecimal.ZERO : paidOnItem);
            this.cancelledFeeItemId = feeInstallmentId;
            this.failedTripFee = null;
            this.feeInstallmentId = null;
        }
        this.feeState = to;
        this.redeliveryFeeCancelledAt = to == FeeState.DROPPED ? Objects.requireNonNull(at, "at") : null;
    }

    /**
     * Review C1 (owner decision 1): Sales withdraw a decision to deliver again before it is released - REDELIVERY → OPEN.
     * Nothing of this case is charged before its own trip's outcome, and a decision never settles another trip's fee
     * (round 3 R3-1), so the decision is simply undone: cause, mode, batch and fee cleared, for Sales to decide again.
     * The audit log keeps who decided and who withdrew.
     *
     * @throws BusinessException {@code DELIVERY_FAILURE_INVALID_TRANSITION} for a case not decided to deliver again, or
     *         released to the warehouse already (terminate it instead: its pick is withdrawn with the rest)
     */
    public void withdrawRedelivery(Instant at) {
        if (!awaitingRelease() || redelivery == null) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION, ("Delivery failure case of "
                    + "receipt %s is %s%s: only a decision to deliver again not yet released is withdrawn").formatted(
                    receiptNumber, status, releasedAt == null ? "" : ", released"));
        }
        this.status = Status.OPEN;
        this.decidedBy = null;
        this.decidedAt = null;
        this.decisionNote = null;
        this.decidedCause = null;
        this.redelivery = null;
        this.withdrawnReason = WithdrawnReason.SALES;
        this.withdrawnAt = Objects.requireNonNull(at, "at");
    }

    /**
     * Round 4 R4-4: Accounting refunded the customer what is owed back, outside the system - the whole figure at once,
     * so a case is either owed something or settled, and nothing is refunded twice.
     *
     * @throws BusinessException {@code VALIDATION_FAILED} (field {@code amount}) when nothing is owed, or for another
     *         amount than what is owed
     */
    public void recordFeeRefund(BigDecimal amount) {
        if (feeRefundOwed.signum() <= 0 || amount == null || amount.compareTo(feeRefundOwed) != 0) {
            throw fieldError("amount", ("Delivery failure case of receipt %s owes %s back; a refund is recorded for "
                    + "that whole amount").formatted(receiptNumber, feeRefundOwed.toPlainString()), "RefundOwed");
        }
        this.feeRefundOwed = BigDecimal.ZERO;
    }

    /**
     * Round 5 m5-3: a refund recorded by mistake was voided - the case owes its {@code amount} back again.
     */
    public void voidFeeRefund(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("A refund voided gives back a positive amount");
        }
        this.feeRefundOwed = feeRefundOwed.add(amount);
    }

    /** The fee item cancelled when the fee last left CHARGED; null when none was. */
    public UUID cancelledFeeItemId() { return cancelledFeeItemId; }
    /**
     * Round 5 R5-4 (owner): from when the customer's answer period counts - the receipt of the goods, or, after a ride
     * the warehouse missed, that withdrawal: the customer had answered, and the seller's own failure never lets the
     * period it answered in run out under them. Null while the goods are on their way back.
     */
    public Instant replyPeriodFrom() {
        if (goodsBackAt == null) {
            return null;
        }
        // Round 6 m6-1: the latest missed ride, whatever happened since - a later withdrawal by Sales (reason SALES)
        // must not take the restart back and reopen the NOTICE footing R5-4 closed.
        return lastMissedRideAt != null && lastMissedRideAt.isAfter(goodsBackAt) ? lastMissedRideAt : goodsBackAt;
    }

    /** When the warehouse last missed these goods' ride; null when it never did. */
    public Instant lastMissedRideAt() {
        return lastMissedRideAt;
    }

    /** Why the last decision to deliver again was withdrawn; null when none was. */
    public WithdrawnReason withdrawnReason() { return withdrawnReason; }
    public Instant withdrawnAt() { return withdrawnAt; }

    /**
     * Round 3 R3-4 (owner): goods riding with the next batch whose batch left without them - a short pick, or partial
     * shipment allowed - never take a trip of their own at the ride-along fee. Their decision is withdrawn after its
     * release: REDELIVERY → OPEN, the decision and the release cleared, nothing charged by the withdrawal; Sales decide
     * again. On a GT case a fee the Accountant entered stays owed (a system withdrawal does not cancel it,
     * {@code DeliveryFailureDecision.feeCancelled}); one not entered yet is no longer entered.
     *
     * @throws IllegalStateException for a case not released to ride with a batch
     */
    public void missedTheRide(Instant at) {
        if (!released() || redelivery == null || redelivery.mode() != RedeliveryMode.WITH_NEXT_BATCH) {
            throw new IllegalStateException("Delivery failure case of receipt " + receiptNumber
                    + " does not ride with a batch released");
        }
        if (!legacy) {
            // P7a: the system withdraws the decision in force; the answer period is not reset (GT-4) and nothing is
            // charged; a fee the Accountant entered stays owed, one not entered yet is no longer entered.
            DeliveryFailureDecision inForce = decisionInForce().orElseThrow(() ->
                    new IllegalStateException("Delivery failure case " + id + " has no decision in force"));
            List<DeliveryFailureDecision> all = new java.util.ArrayList<>(decisions);
            all.set(all.indexOf(inForce), inForce.withdrawn("MISSED_RIDE: its batch left without the goods", null,
                    Objects.requireNonNull(at, "at")));
            this.decisions = List.copyOf(all);
            this.status = Status.OPEN;
            this.decidedBy = null;
            this.decidedAt = null;
            this.decisionNote = null;
            this.redelivery = null;
            this.releasedAt = null;
            this.releasedBy = null;
            this.withdrawnReason = WithdrawnReason.MISSED_RIDE;
            this.withdrawnAt = at;
            return;
        }
        this.status = Status.OPEN;
        this.decidedBy = null;
        this.decidedAt = null;
        this.decisionNote = null;
        this.decidedCause = null;
        this.redelivery = null;
        this.releasedAt = null;
        this.releasedBy = null;
        this.withdrawnReason = WithdrawnReason.MISSED_RIDE;
        this.withdrawnAt = Objects.requireNonNull(at, "at");
        this.lastMissedRideAt = at;
    }

    /** Whether it is delivered again on a trip of its own (decided since PR 2). */
    public boolean ownTrip() {
        return redelivery != null && redelivery.mode() == RedeliveryMode.OWN_TRIP;
    }

    /** Whether it is delivered again with delivery batch {@code batchId}. */
    public boolean ridesWith(UUID batchId) {
        return redelivery != null && redelivery.mode() == RedeliveryMode.WITH_NEXT_BATCH
                && redelivery.travelsWithBatchId().equals(batchId);
    }

    /**
     * Sales cancel what was not delivered: OPEN or REDELIVERY → CANCELLED. From OPEN this is Sales' decision on the
     * case, and they record the cause they found ({@code decidedCause}, required: the reports and the redelivery fee
     * read it, never the carrier's {@link #failureReason}). From REDELIVERY the first decision stays on record - who
     * decided to deliver again, the cause found then, the mode and the fee they entered, none of it charged since the
     * goods were not handed over again (spec A7; a case decided before PR 2 keeps the failed-trip fee it was charged) -
     * so {@code decidedCause} is ignored, and the cancellation is who closed it and why.
     *
     * @throws BusinessException {@code DELIVERY_FAILURE_INVALID_TRANSITION} for a closed case; {@code VALIDATION_FAILED}
     *         (field {@code cause}) for an OPEN case without a cause, or a blank note
     */
    public void cancel(String note, DeliveryFailureReason decidedCause, UUID by, Instant at) {
        cancel(note, decidedCause, null, by, at);
    }

    /**
     * The same, recording on what footing Sales terminated (review item 9) - required by the caller where the
     * cancellation closes what was not delivered; null where it only records goods owed to nobody.
     */
    public void cancel(String note, DeliveryFailureReason decidedCause, TerminationBasis basis, UUID by, Instant at) {
        if (!legacy) {
            // P7a: a GT case records whose fault it was on its decision, never a D58 cause.
            close(note, by, at);
            this.closedReason = ClosedReason.TERMINATED;
            this.terminationBasis = basis;
            return;
        }
        if (status == Status.OPEN && decidedCause == null) {
            String message = "Deciding a delivery failure case records the cause Sales found";
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, message,
                    List.of(new com.stockflow.common.api.FieldError("cause", message, "NotNull")));
        }
        boolean decides = status == Status.OPEN;
        close(note, by, at);
        if (decides) {
            this.decidedCause = decidedCause;
        }
        // A redelivery withdrawn by a termination is terminated on a footing too, whatever was decided first.
        this.terminationBasis = basis;
    }

    /**
     * The system's own closure of a case opened at a receipt that settled its shipment at once (a carrier-path return,
     * closure {@code RECORDED_ON_RETURN}): OPEN → CANCELLED with no cause - nobody decided anything. Every decision by
     * Sales goes through {@link #cancel(String, DeliveryFailureReason, UUID, Instant)}.
     */
    public void cancel(String note, UUID by, Instant at) {
        close(note, by, at);
        if (!legacy) {
            // A GT case the system closes is one whose goods nobody is owed any more: the rest of the order was closed.
            this.closedReason = ClosedReason.TERMINATED;
        }
    }

    private void close(String note, UUID by, Instant at) {
        if (status.isClosed()) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION, ("Delivery failure case of "
                    + "receipt %s is %s and is not decided again").formatted(receiptNumber, status));
        }
        requireNote(note);
        Objects.requireNonNull(by, "by");
        Objects.requireNonNull(at, "at");
        if (status == Status.OPEN || decidedAt == null) {
            this.decidedBy = by;
            this.decidedAt = at;
            this.decisionNote = note.strip();
        } else {
            String both = decisionNote + " | cancelled: " + note.strip();
            this.decisionNote = both.length() > 1000 ? both.substring(0, 1000) : both;
        }
        this.status = Status.CANCELLED;
        this.closedAt = at;
        this.closedBy = by;
    }

    private void requireStatus(Status wanted, String what) {
        if (status != wanted) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION, ("Delivery failure case of "
                    + "receipt %s is %s; only an %s case can %s").formatted(receiptNumber, status, wanted, what));
        }
    }

    private static void requireNote(String note) {
        if (note == null || note.isBlank() || note.strip().length() > 1000) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "The decision says why, in at most 1000 characters");
        }
    }

    /**
     * Refuses a case whose units are not whole cartons of their lines (WF-05 review N3). A line is ordered in cartons
     * of its {@code unitsPerCarton}, and its stock is held and allocated a whole carton at a time, so a shipment leaves
     * - and comes back - as whole cartons. A remainder below a carton could be held but never released: the release
     * allocates whole cartons only ({@code StockAllocator.plan} skips a carton larger than what is still needed), and
     * the case would wait for good. Such a case is a defect upstream, refused rather than opened.
     *
     * @param unitsPerCarton each line's carton size; a line missing, or 1, is not ordered in cartons
     * @throws IllegalStateException naming the first line whose units are not whole cartons
     */
    public void requireWholeCartons(Map<UUID, Integer> unitsPerCarton) {
        units.keySet().forEach(line -> requireWholeCartons(line, unitsPerCarton.getOrDefault(line, 1)));
    }

    /**
     * The whole cartons of order line {@code lineId} still to hold for this case, {@code heldUnits} of it held already:
     * what the goods that came back are held again by. Never a part of a carton ({@link #requireWholeCartons(Map)}).
     *
     * @param unitsPerCarton the line's carton size; 1 for a line not ordered in cartons
     * @throws IllegalStateException when the line's units, or what is still missing of them, are not whole cartons
     */
    public int cartonsToHold(UUID lineId, int unitsPerCarton, int heldUnits) {
        requireWholeCartons(lineId, unitsPerCarton);
        int missing = units.getOrDefault(lineId, 0) - heldUnits;
        if (missing <= 0) {
            return 0;
        }
        if (missing % unitsPerCarton != 0) {
            throw new IllegalStateException(("Delivery failure case of receipt %s: %d unit(s) of line %s are still to "
                    + "hold, not whole cartons of %d").formatted(receiptNumber, missing, lineId, unitsPerCarton));
        }
        return missing / unitsPerCarton;
    }

    /**
     * The units of order line {@code lineId} (of SKU {@code sku}) this case wants held now (review stock M2; 17 §4.15
     * step 63, 03 BR-14): while it is OPEN only the goods that actually came back and were put into stock - the units
     * of its cartons of that SKU not recorded {@code NOT_STOCKED} - since nothing is owed back to the customer until
     * Sales decide, and holding other stock of the SKU would starve the customer's other orders for a delivery nobody
     * decided. Once Sales decided to deliver again (PR 2) the whole of its units, waiting for stock to make up what did
     * not come back (step 65). Never more than its units.
     */
    public int unitsWanted(UUID lineId, String sku, java.util.Set<String> putAway) {
        int of = units.getOrDefault(lineId, 0);
        if (status != Status.OPEN) {
            return of;
        }
        // Review stock S3 (17 §4.15 step 63: "thùng gỡ cách ly, cất xong"): a carton still in quarantine is not held
        // for yet - holding the SKU's other free stock in its place would take it from other orders while QC may still
        // write the carton off.
        int restocked = cartons.stream().filter(carton -> carton.sku().equals(sku) && carton.restocked()
                        && putAway.contains(carton.lpn())).mapToInt(Carton::quantity).sum();
        return Math.min(of, restocked);
    }

    /**
     * The whole cartons still to hold of {@code wantedUnits} with {@code heldUnits} held: rounded down, never thrown on -
     * review stock M3: a case whose units are not whole cartons (a defect upstream, which the receipt logs) must not
     * stop every other order's top-up; it is held what whole cartons it can be.
     */
    public static int wholeCartonsToHold(int wantedUnits, int unitsPerCarton, int heldUnits) {
        if (unitsPerCarton < 1) {
            throw new IllegalArgumentException("A carton holds at least one unit");
        }
        return Math.max(0, wantedUnits - heldUnits) / unitsPerCarton;
    }

    /** Whether every line's units are whole cartons of it (WF-05 review N3) - asked without throwing. */
    public boolean inWholeCartons(Map<UUID, Integer> unitsPerCarton) {
        return units.entrySet().stream().allMatch(line -> {
            int perCarton = unitsPerCarton.getOrDefault(line.getKey(), 1);
            return perCarton >= 1 && line.getValue() % perCarton == 0;
        });
    }

    private void requireWholeCartons(UUID lineId, int unitsPerCarton) {
        if (unitsPerCarton < 1) {
            throw new IllegalArgumentException("A carton holds at least one unit");
        }
        int of = units.getOrDefault(lineId, 0);
        if (of % unitsPerCarton != 0) {
            throw new IllegalStateException(("Delivery failure case of receipt %s: %d unit(s) of line %s came back, "
                    + "not whole cartons of %d").formatted(receiptNumber, of, lineId, unitsPerCarton));
        }
    }

    /** Every unit it is about, over its lines. */
    public int totalUnits() {
        return units.values().stream().mapToInt(Integer::intValue).sum();
    }

    public UUID id() { return id; }
    public UUID orderId() { return orderId; }
    public UUID shipmentId() { return shipmentId; }
    /** The delivery batch the returned shipment carried; null for an order without a delivery schedule. */
    public UUID deliveryBatchId() { return deliveryBatchId; }
    public UUID receiptId() { return receiptId; }
    public String receiptNumber() { return receiptNumber; }
    public UUID warehouseId() { return warehouseId; }
    public DeliveryFailureReason failureReason() { return failureReason; }
    public String failureNote() { return failureNote; }
    /** The returned shipment's units per order line. */
    public Map<UUID, Integer> units() { return units; }
    public List<Carton> cartons() { return cartons; }
    public Instant openedAt() { return openedAt; }
    public Status status() { return status; }
    public UUID decidedBy() { return decidedBy; }
    public Instant decidedAt() { return decidedAt; }
    public String decisionNote() { return decisionNote; }
    public BigDecimal failedTripFee() { return failedTripFee; }
    public UUID feeInstallmentId() { return feeInstallmentId; }
    public boolean carrierClaim() { return carrierClaim; }
    public Instant releasedAt() { return releasedAt; }
    public UUID releasedBy() { return releasedBy; }
    public UUID redeliveryShipmentId() { return redeliveryShipmentId; }
    public Instant redeliveredAt() { return redeliveredAt; }
    public Instant closedAt() { return closedAt; }
    public UUID closedBy() { return closedBy; }
    /** The cause Sales recorded when they decided; null while OPEN, on a system closure, and on older decisions. */
    public DeliveryFailureReason decidedCause() { return decidedCause; }
    /** When the return receipt was confirmed; null while the goods are on their way back. */
    public Instant goodsBackAt() { return goodsBackAt; }
    /** On what footing Sales terminated; null unless a Sales termination recorded it. */
    public TerminationBasis terminationBasis() { return terminationBasis; }
    /** Sales' decision to deliver again with its fee; null while OPEN, when terminated from OPEN, and before PR 2. */
    public Redelivery redelivery() { return redelivery; }
    /** How the goods are delivered again; null without a {@link #redelivery()}. */
    public RedeliveryMode redeliveryMode() { return redelivery == null ? null : redelivery.mode(); }
    /** When the fee of a redelivery that failed for a cause not the customer's was dropped; null otherwise. */
    public Instant redeliveryFeeCancelledAt() { return redeliveryFeeCancelledAt; }
    public long version() { return version; }
}
