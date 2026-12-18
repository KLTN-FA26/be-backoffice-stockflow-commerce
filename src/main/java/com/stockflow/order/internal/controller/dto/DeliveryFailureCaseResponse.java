package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A delivery failure case (WF-05 fix plan, sections 2-3): a shipment the carrier brought back, received on a return
 * receipt. A return for LOST or DAMAGED is the carrier's: the receipt settles it and the system closes its case as a
 * record ({@code closure} RECORDED_ON_RETURN). Any other reason, or none, waits for Sales (redelivery spec R1, r2): the
 * case is OPEN, {@code awaitingDecision}, until Sales terminate (and, in PR 2, deliver again).
 *
 * <p>The people, the customer and the warehouse carry their names beside their ids, looked up once per answer, so the
 * screen needs no identity, customer or warehouse permission to say who and where.</p>
 */
@Schema(name = "DeliveryFailureCase")
public record DeliveryFailureCaseResponse(
        UUID caseId,
        UUID orderId,
        @Schema(example = "SO-20261108-000007") String orderNumber,
        UUID customerId,
        @Schema(description = "The order's status now: ON_HOLD while a return waits for Sales; RETURNED or "
                + "PARTIALLY_FULFILLED after a carrier's return or a termination, on to REFUNDED / PARTIALLY_REFUNDED")
        String orderStatus,
        @Schema(description = "The shipment that came back") UUID shipmentId,
        @Schema(description = "The delivery batch it carried; null for an order without a delivery schedule",
                nullable = true) UUID deliveryBatchId,
        @Schema(nullable = true) UUID receiptId,
        @Schema(description = "The return receipt the goods came back on; null while they are on their way back",
                nullable = true) String receiptNumber,
        @Schema(description = "The warehouse they came back to") UUID warehouseId,
        @Schema(allowableValues = {"CUSTOMER_ABSENT", "REFUSED", "WRONG_ADDRESS", "LOST", "DAMAGED", "OTHER"})
        String failureReason,
        @Schema(nullable = true) String failureNote,
        @Schema(description = "Deprecated (redelivery spec r2): REFUSED or WRONG_ADDRESS, the rule of the removed "
                + "failed-trip fee. Use customerAttributable and decidedCauseCustomerAttributable", deprecated = true)
        boolean customerPaysFailedTrip,
        @Schema(description = "OPEN: awaiting Sales' decision (see awaitingDecision). CANCELLED: closed - see closure. "
                + "REDELIVERY / REDELIVERED: decided to deliver again",
                allowableValues = {"OPEN", "REDELIVERY", "REDELIVERED", "CANCELLED"}) String status,
        @Schema(description = "WF-05 F-4: how a CANCELLED case was closed - RECORDED_ON_RETURN (by the system: the return "
                + "receipt of a LOST or DAMAGED shipment settled it, nothing was owed, the case only records what came "
                + "back) or CANCELLED_BY_SALES (Sales terminated what was not delivered); null while it is not CANCELLED",
                allowableValues = {"RECORDED_ON_RETURN", "CANCELLED_BY_SALES"}, nullable = true) String closure,
        Instant openedAt,
        @Schema(nullable = true) UUID decidedBy,
        @Schema(nullable = true) Instant decidedAt,
        @Schema(description = "What Sales wrote when they decided; null for a case the system closed (closure "
                + "RECORDED_ON_RETURN) - show the closure's label instead", nullable = true) String decisionNote,
        @Schema(description = "The redelivery fee with VAT owed on the fee item, set when the trip delivering the "
                + "goods again has its outcome - delivered, or back again for a cause of the customer's - and the fee "
                + "is above 0 (on cases decided before PR 2: the old failed-trip fee); null while that trip is under "
                + "way, when the fee was dropped (redeliveryFeeCancelledAt) and when nothing is charged",
                nullable = true)
        BigDecimal failedTripFee,
        @Schema(description = "The fee item (installment) owing it", nullable = true) UUID feeInstallmentId,
        @Schema(description = "Nothing charged: the cost is claimed from the carrier, outside the system")
        boolean carrierClaim,
        @Schema(description = "Decided to deliver again, every unit held at the warehouse, not released yet: the "
                + "warehouse manager may release the order") boolean readyForRelease,
        @Schema(nullable = true) Instant releasedAt,
        @Schema(nullable = true) UUID releasedBy,
        @Schema(description = "The shipment that delivered the goods again", nullable = true) UUID redeliveryShipmentId,
        @Schema(nullable = true) Instant redeliveredAt,
        @Schema(nullable = true) Instant closedAt,
        List<Line> lines,
        List<Carton> cartons,
        long version,
        @Schema(description = "Who decided the case: full name, else username; null when decidedBy is null or unknown",
                nullable = true) String decidedByName,
        @Schema(description = "Who released the redelivery; null when releasedBy is null or unknown", nullable = true)
        String releasedByName,
        @Schema(description = "The customer's registered name; null when the customer record is gone", nullable = true)
        String customerName,
        @Schema(description = "The code the customer is known by; set where customerName is", nullable = true)
        String customerCode,
        @Schema(description = "The code (prefix) of the warehouse the goods came back to", example = "HCM",
                nullable = true) String warehouseCode,
        @Schema(description = "That warehouse's name", nullable = true) String warehouseName,
        @Schema(description = "The shipment's recorded failureReason is one of the customer's three (CUSTOMER_ABSENT, "
                + "REFUSED, WRONG_ADDRESS). Informative only: OTHER and none wait for Sales too")
        boolean customerAttributable,
        @Schema(description = "The actual cause Sales recorded when they decided; null while OPEN, on a system closure "
                + "and on older decisions",
                allowableValues = {"CUSTOMER_ABSENT", "REFUSED", "WRONG_ADDRESS", "LOST", "DAMAGED", "OTHER"},
                nullable = true) String decidedCause,
        @Schema(description = "decidedCause is one of the customer's three: only then may a redelivery fee be above 0 "
                + "(PR 2)") boolean decidedCauseCustomerAttributable,
        @Schema(description = "OPEN and the order owes the shipment's units: Sales must decide")
        boolean awaitingDecision,
        @Schema(description = "The days the customer has to answer: the contract's, or the configured default for a "
                + "contract without the failed-delivery clause; null when not awaitingDecision", nullable = true)
        Integer replyDays,
        @Schema(description = "When those days end, counted from openedAt in calendar days of Asia/Ho_Chi_Minh: the "
                + "start of the day after the last one; null when not awaitingDecision", nullable = true)
        Instant decisionDueAt,
        @Schema(description = "awaitingDecision and decisionDueAt has passed") boolean overdue,
        @Schema(description = "The order's contract prints the failed-delivery clause (contracts drawn up after it "
                + "existed)") boolean contractHasFailedDeliveryClause,
        @Schema(description = "17 §4.15 step 62: the case was opened at the carrier's report and its goods are still on "
                + "their way back - receiptId, receiptNumber and goodsBackAt are null until the receipt")
        boolean awaitingReceipt,
        @Schema(description = "When the warehouse confirmed the return receipt: the customer's answer period counts "
                + "from it; null while the goods are on their way back", nullable = true) Instant goodsBackAt,
        @Schema(description = "On what footing Sales terminated: AGREED (the customer agreed) or NOTICE (terminated by "
                + "notice after the customer's silence); null unless a Sales termination recorded it",
                allowableValues = {"AGREED", "NOTICE"}, nullable = true) String terminationBasis,
        @Schema(description = "How Sales decided to deliver again; null before a redelivery was decided",
                allowableValues = {"OWN_TRIP", "WITH_NEXT_BATCH"}, nullable = true) String redeliveryMode,
        @Schema(description = "WITH_NEXT_BATCH: the batch the goods ride with", nullable = true)
        UUID travelsWithBatchId,
        @Schema(description = "WITH_NEXT_BATCH: that batch's seq", nullable = true) Integer travelsWithBatchSeq,
        @Schema(description = "The redelivery fee Sales entered, VND before VAT, whole; 0 = free", nullable = true)
        BigDecimal redeliveryFeeNet,
        @Schema(description = "The STANDARD VAT rate of the decision day, fixed on the case (%)", nullable = true)
        BigDecimal redeliveryFeeTaxRate,
        @Schema(description = "Its VAT, whole VND", nullable = true) BigDecimal redeliveryFeeTax,
        @Schema(description = "redeliveryFeeNet + redeliveryFeeTax: what the fee item owes once the trip delivering "
                + "the goods again has its outcome (failedTripFee then)", nullable = true) BigDecimal redeliveryFeeTotal,
        @Schema(description = "awaitingDecision: the batch WITH_NEXT_BATCH would ride with now; null when there is "
                + "none (only OWN_TRIP or TERMINATE then)", nullable = true) NextBatch nextBatch,
        @Schema(description = "What may be decided now: OWN_TRIP, WITH_NEXT_BATCH, TERMINATE (terminating a "
                + "REDELIVERY withdraws it, picked or not; one not released may also be withdrawn back to OPEN)")
        List<String> decisionOptions,
        @Schema(description = "Whether a termination by notice (basis NOTICE) is allowed now: the goods are back and "
                + "the customer's answer period is over (17 §4.15 step 66). AGREED needs neither")
        boolean noticeAllowed,
        @Schema(description = "CANCELLED by Sales: the cancellation fee the termination kept, VND (the order's "
                + "closure); null otherwise", nullable = true) BigDecimal terminationFee,
        @Schema(description = "Who bears that fee (D50): the customer is charged it, or the company bears it", nullable = true)
        com.stockflow.order.api.CancellationFeeBearer terminationFeeBearer,
        @Schema(description = "When the redelivery fee was dropped: the trip delivering the goods again came back "
                + "LOST, DAMAGED or for a cause not the customer's - never charged nor invoiced", nullable = true)
        Instant redeliveryFeeCancelledAt,
        @Schema(description = "Round 3: where the redelivery fee stands from the handover on, re-evaluated from the "
                + "facts of its trip - PENDING (its outcome, or the cause Sales record on the case of its goods, not "
                + "known yet), CHARGED (owed: failedTripFee on feeInstallmentId), DROPPED; null without a fee above 0 "
                + "handed over", nullable = true, allowableValues = {"PENDING", "CHARGED", "DROPPED"})
        String redeliveryFeeState,
        @Schema(description = "What was paid on the redelivery fee item cancelled since and not refunded yet - owed "
                + "back to the customer, VND; 0 when none (Accounting records the refund, or a charge made again counts "
                + "that money again)") BigDecimal redeliveryFeeRefundOwed,
        @Schema(description = "Round 4: why the last decision to deliver again was withdrawn - SALES (before its "
                + "release) or MISSED_RIDE (its batch left without the goods riding with it); null when none was",
                nullable = true, allowableValues = {"SALES", "MISSED_RIDE"}) String redeliveryWithdrawnReason,
        @Schema(description = "When it was withdrawn", nullable = true) Instant redeliveryWithdrawnAt,
        @Schema(description = "WF-05 2026-12-03: released on a trip of its own with every carton still in the dispatch "
                + "area - picked where it waits, so the order is at the carton check until the handover; false "
                + "otherwise") boolean straightToCheck,
        @Schema(description = "P7a: a case of the earlier design (D58), read only - never decided again; its fee "
                + "refunds still work") boolean legacy,
        @Schema(description = "The shipment's code", nullable = true) String shipmentCode,
        @Schema(description = "The seq of the shipment's delivery batch", nullable = true) Integer deliveryBatchSeq,
        @Schema(description = "P7a (GT-4): the day the shipment first failed", nullable = true)
        java.time.LocalDate firstFailedOn,
        @Schema(description = "P7a (GT-4): the customer's last day to answer - never reset, not even by a redelivery "
                + "that failed again (GT-30); NOTICE only after it", nullable = true) java.time.LocalDate replyDueOn,
        @Schema(description = "P7a (GT-1): whose fault Sales found it was, of the decision in force (FaultGroup: the "
                + "customer's or the seller's)", nullable = true) String faultGroup,
        @Schema(description = "P7a: why a GT case closed", nullable = true,
                allowableValues = {"REDELIVERED", "TERMINATED", "OUTCOME_CORRECTED"}) String closedReason,
        @Schema(description = "P7a: the goods of the shipment that failed are back in the warehouse (its return receipt "
                + "confirmed) - what a redelivery waits for") boolean goodsBack,
        @Schema(description = "P7a: what Sales may decide now, for either fault (a SELLER fault leaves the three "
                + "REDELIVER_* only)") List<String> allowedDecisions,
        @Schema(description = "P7a: the batches the goods may ride with now") List<RideableBatch> nextBatches,
        @Schema(description = "P7a: every decision recorded on the case, oldest first") List<Decision> decisions,
        @Schema(description = "P7a (GT-30): the shipment whose failure the case answers now", nullable = true)
        UUID failedShipmentId,
        @Schema(description = "P7a: the order's address amendments in force - what REDELIVER_NEW_ADDRESS names; empty "
                + "on a legacy case") List<AddressAmendment> addressAmendments) {

    /** P7a: an address amendment of the order in force. */
    public record AddressAmendment(UUID amendmentId, String address, Instant effectiveAt) {
    }

    /** P7a: a batch a redelivery may ride with. */
    public record RideableBatch(UUID deliveryBatchId, int seq, UUID warehouseId) {
    }

    /** P7a: one decision of the case (contract {@code decisions[]}). */
    public record Decision(UUID decisionId, int seq, String decision, String faultGroup, String basisNote,
                           @Schema(nullable = true) UUID travelsWithBatchId,
                           @Schema(nullable = true) UUID addressAmendmentId,
                           @Schema(nullable = true) String terminationBasis,
                           @Schema(nullable = true) BigDecimal cancellationFee,
                           @Schema(nullable = true) String cancellationFeeBearer,
                           @Schema(nullable = true) BigDecimal redeliveryFee,
                           @Schema(nullable = true) BigDecimal redeliveryFeeTax,
                           @Schema(nullable = true) UUID feeInstallmentId,
                           @Schema(nullable = true) UUID redeliveryShipmentId,
                           @Schema(nullable = true) String redeliveryShipmentCode, Instant decidedAt,
                           UUID decidedBy, @Schema(nullable = true) String decidedByName, boolean onBehalf,
                           @Schema(nullable = true) Instant withdrawnAt,
                           @Schema(nullable = true) String withdrawnReason,
                           @Schema(description = "A fee is to be entered by the Accountant: a redelivery for the "
                                   + "customer's fault under the failed-delivery clause (owner decision 18/12/2026)")
                           boolean feeExpected,
                           @Schema(description = "Expected, not entered yet, and the decision still stands")
                           boolean feePending,
                           @Schema(nullable = true, description = "When the Accountant entered the fee (0 included)")
                           Instant feeEnteredAt,
                           @Schema(nullable = true) UUID feeEnteredBy,
                           @Schema(nullable = true) String feeEnteredByName) {
    }

    /** A later delivery batch of the order. */
    public record NextBatch(UUID id, int seq, @Schema(nullable = true) java.time.LocalDate windowStart,
                            @Schema(nullable = true) java.time.LocalDate windowEnd) {
    }

    /** The units of an order line that came back, and how many are held for the order again. */
    public record Line(UUID orderLineId, int units, int heldUnits) {
    }

    /** A carton received back, with the condition the warehouse noted. */
    public record Carton(String lpn, String sku, @Schema(nullable = true) String lotNumber,
                         @Schema(description = "The units counted inside it when it came back (WF-05 Q-18) - fewer "
                                 + "than its label when it was opened, 0 when empty") int quantity,
                         @Schema(description = "Dented, wet, opened...; null when nothing was noted. Starts with "
                                 + "NOT_STOCKED when the carton came back opened and was not put into stock (Q-18)",
                                 nullable = true)
                         String condition) {
    }

    /** F-4: the closure of a CANCELLED case the system made, recorded with the note {@code systemNote}. */
    public static String closureOf(String status, String decisionNote, String systemNote) {
        if (!"CANCELLED".equals(status)) {
            return null;
        }
        return systemNote.equals(decisionNote) ? "RECORDED_ON_RETURN" : "CANCELLED_BY_SALES";
    }
}
