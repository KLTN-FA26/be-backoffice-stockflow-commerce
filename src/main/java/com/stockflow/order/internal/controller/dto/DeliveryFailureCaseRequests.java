package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** What Sales send to decide a delivery failure case (WF-05 fix plan, section 2). */
public final class DeliveryFailureCaseRequests {

    private DeliveryFailureCaseRequests() {
    }

    /** P7a (contract {@code DecisionRequest}; 17 §4.15 step 64): Sales decide a GT delivery failure case. */
    @Schema(name = "DeliveryFailureDecisionRequest", description = "Whose fault, on what basis, and one of five "
            + "directions; the fee, if any, is due at once")
    public record Decision(
            @jakarta.validation.constraints.NotNull(message = "version is required") Long version,
            @jakarta.validation.constraints.NotNull(message = "faultGroup is required")
            com.stockflow.order.internal.domain.DeliveryFailureDecision.FaultGroup faultGroup,
            @NotBlank(message = "basisNote is required") @Size(max = 1000) String basisNote,
            @jakarta.validation.constraints.NotNull(message = "decision is required")
            com.stockflow.order.internal.domain.DeliveryFailureDecision.Kind decision,
            @Schema(nullable = true) java.util.UUID travelsWithBatchId,
            @Schema(nullable = true) java.util.UUID addressAmendmentId,
            @Schema(nullable = true)
            com.stockflow.order.internal.domain.DeliveryFailureCase.TerminationBasis terminationBasis,
            @Schema(nullable = true) @jakarta.validation.constraints.PositiveOrZero java.math.BigDecimal cancellationFee,
            @Schema(nullable = true) com.stockflow.order.api.CancellationFeeBearer cancellationFeeBearer) {
    }

    /** Owner decision 18/12/2026: the Accountant enters the redelivery fee of a decision, once. */
    @Schema(name = "DeliveryFailureFeeEntryRequest", description = "The redelivery fee of a decision, entered by the "
            + "Accountant once: before VAT, whole VND, 0 for none")
    public record FeeEntry(
            @Schema(description = "VND before VAT, whole, 0 to 999 999 999 999")
            @jakarta.validation.constraints.NotNull(message = "amount is required")
            @jakarta.validation.constraints.PositiveOrZero(message = "amount is not negative")
            @jakarta.validation.constraints.Digits(integer = 12, fraction = 0, message = "amount is whole VND")
            java.math.BigDecimal amount,
            @Schema(description = "The case's version as read")
            @jakarta.validation.constraints.NotNull(message = "version is required") Long version) {
    }

    /** P7a: Sales withdraw the decision in force. */
    @Schema(name = "DeliveryFailureDecisionWithdrawalRequest")
    public record DecisionWithdrawal(
            @NotBlank(message = "reason is required") @Size(max = 1000) String reason,
            @jakarta.validation.constraints.NotNull(message = "version is required") Long version) {
    }

    /** Round 4 R4-4: Accounting record the refund of what a case owes back. */
    @Schema(name = "DeliveryFailureFeeRefundRequest", description = "A refund made outside the system of what the "
            + "case owes back: the whole figure, when, and its reference")
    public record FeeRefund(
            @Schema(description = "VND, the case's whole redeliveryFeeRefundOwed")
            @jakarta.validation.constraints.NotNull(message = "amount is required") java.math.BigDecimal amount,
            @Schema(description = "The day the refund was made, today or before")
            @jakarta.validation.constraints.NotNull(message = "refundedOn is required") java.time.LocalDate refundedOn,
            @Schema(description = "Bank reference or voucher number")
            @NotBlank(message = "reference is required") @Size(max = 100) String reference,
            @Schema(nullable = true) @Size(max = 1000) String note) {
    }

    /** Round 5 m5-3: Accounting void a refund recorded by mistake. */
    @Schema(name = "DeliveryFailureFeeRefundVoidRequest", description = "Void a refund recorded by mistake: the case "
            + "owes its amount back again")
    public record FeeRefundVoid(
            @Schema(description = "Why it was recorded by mistake")
            @NotBlank(message = "reason is required") @Size(max = 500) String reason) {
    }

    /** Owner decision 1: withdraw a decision to deliver again before its release. */
    @Schema(name = "DeliveryFailureRedeliveryWithdrawalRequest", description = "Withdraw a decision to deliver again "
            + "that the warehouse has not released: the case is OPEN again for a new decision")
    public record RedeliveryWithdrawal(
            @Schema(description = "Why, in the staff's words")
            @NotBlank(message = "note is required") @Size(max = 1000) String note) {
    }

    /** (a) Deliver the goods again (redelivery spec R2a / R2b, r2; 17 §4.15 step 64-64a). */
    @Schema(name = "DeliveryFailureRedeliveryRequest", description = "Deliver again the goods of a shipment that came "
            + "back, on a trip of their own or with the next batch, with the redelivery fee")
    public record Redelivery(

            @Schema(description = "OWN_TRIP: a trip of its own (the next batch waits for its handover); "
                    + "WITH_NEXT_BATCH: released with the earliest later batch not released yet and loaded on the "
                    + "same vehicle", allowableValues = {"OWN_TRIP", "WITH_NEXT_BATCH"})
            @jakarta.validation.constraints.NotNull(message = "mode is required")
            com.stockflow.order.internal.domain.RedeliveryMode mode,

            @Schema(description = "WITH_NEXT_BATCH only: the case's nextBatch.id, sent back (409 DELIVERY_BATCH_NOT_NEXT "
                    + "when the schedule moved meanwhile)", nullable = true)
            java.util.UUID travelsWithBatchId,

            @Schema(description = "The actual cause Sales found: CUSTOMER_ABSENT, REFUSED, WRONG_ADDRESS (the "
                    + "customer's), DAMAGED, LOST, OTHER (not the customer's). A fee above 0 needs one of the first "
                    + "three")
            @jakarta.validation.constraints.NotNull(message = "cause is required")
            com.stockflow.order.api.DeliveryFailureReason cause,

            @Schema(description = "Required for both modes, no default: VND before VAT, whole, 0 or more (0 = free). "
                    + "Above 0 only for a customer's cause and a contract with the failed-delivery clause",
                    example = "500000")
            @jakarta.validation.constraints.NotNull(message = "redeliveryFee is required; 0 when nothing is charged")
            @jakarta.validation.constraints.DecimalMin(value = "0", message = "redeliveryFee is 0 or more")
            @jakarta.validation.constraints.Digits(integer = 15, fraction = 0,
                    message = "redeliveryFee is in whole dong")
            java.math.BigDecimal redeliveryFee,

            @Schema(example = "Khách hẹn nhận lại thứ Sáu")
            @NotBlank(message = "note is required")
            @Size(max = 1000, message = "note is at most 1000 characters")
            String note
    ) {
    }

    /** (b) Cancel what was not delivered. */
    @Schema(name = "DeliveryFailureCancellationRequest", description = "Cancel what a failed delivery left "
            + "undelivered: the rest of the order is closed")
    public record Cancellation(

            @Schema(example = "Khách không nhận lại hàng; hai bên thống nhất huỷ phần chưa giao")
            @NotBlank(message = "note is required")
            @Size(max = 1000, message = "note is at most 1000 characters")
            String note,

            @Schema(description = "The amount agreed with the customer for the goods already made, at most their "
                    + "value: goods printed to the customer's design are not refunded by default. The money collected "
                    + "pays it first, the rest above the goods delivered is refundable, what it does not cover is "
                    + "owed on a fee item", nullable = true)
            @Valid
            CancellationFeeRequest agreedFee,

            @Schema(description = "Who bears the agreed fee (D46, D50): the customer is charged it, or the company bears it - the "
                    + "customer is charged nothing. Required with agreedFee, no default; refused without one", nullable = true)
            com.stockflow.order.api.CancellationFeeBearer feeBearer,

            @Schema(description = "The actual cause Sales found, as agreed with the customer (redelivery spec r2): "
                    + "CUSTOMER_ABSENT, REFUSED, WRONG_ADDRESS (the customer's), DAMAGED, LOST, OTHER (not the "
                    + "customer's). Required when the case is OPEN (400 VALIDATION_FAILED, field cause); ignored when a "
                    + "redelivery is withdrawn. Recorded on the case as decidedCause; the shipment's failureReason "
                    + "stays as the carrier gave it", nullable = true)
            com.stockflow.order.api.DeliveryFailureReason cause,

            @Schema(description = "On what footing Sales terminate (review item 9): AGREED - the customer agreed to "
                    + "cancel what was not delivered; NOTICE - the company terminated by notice after the customer "
                    + "stayed silent past the contract's days (17 §4.15 step 66). Required for a termination (400 "
                    + "VALIDATION_FAILED, field basis) - only a stray record of goods owed to nobody takes none; NOTICE "
                    + "only once the goods are back and the answer period passed on every case it decides (the case's "
                    + "noticeAllowed; 400 VALIDATION_FAILED, field basis, otherwise); stored on every case it decides",
                    nullable = true,
                    allowableValues = {"AGREED", "NOTICE"})
            com.stockflow.order.internal.domain.DeliveryFailureCase.TerminationBasis basis,

            @Schema(description = "The actual cause of every OTHER open case of the order the termination closes, by "
                    + "case id (review lifecycle m1: never one cause for every case). Required for each such case "
                    + "(400 VALIDATION_FAILED, field otherCauses)", nullable = true)
            java.util.Map<java.util.UUID, com.stockflow.order.api.DeliveryFailureReason> otherCauses
    ) {

        /** Without a cause: a client written before r2. */
        public Cancellation(String note, CancellationFeeRequest agreedFee,
                            com.stockflow.order.api.CancellationFeeBearer feeBearer) {
            this(note, agreedFee, feeBearer, null, null, null);
        }
    }
}
