package com.stockflow.payment.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * P8 (kltn-docs 15 §4.5, §5.2, §5.6, BR-36, BR-39): what the system owes a customer on an order, their choice, and the
 * credits they kept - the request and response bodies of the payables and credits endpoints.
 */
public final class CustomerPayableResponses {

    private CustomerPayableResponses() {
    }

    /** The order's money owed to its customer (15 §5.2), and each sum with its choice. */
    @Schema(name = "OrderPayables")
    public record OrderPayables(UUID orderId, String orderNumber, String currency,
                                @Schema(description = "\"Phải hoàn\": the payables in force") BigDecimal refundable,
                                @Schema(description = "\"Đã hoàn\": the live refund records") BigDecimal refunded,
                                @Schema(description = "\"Đã chuyển thành khoản trừ\": kept as credits, less what was "
                                        + "turned back into a refund") BigDecimal credited,
                                @Schema(description = "\"Còn phải hoàn\" = refundable - refunded - credited, never below "
                                        + "zero") BigDecimal remaining,
                                List<Payable> payables, List<CreditSummary> credits) {
    }

    /** One sum payable to the customer. */
    @Schema(name = "CustomerPayable")
    public record Payable(UUID payableId, UUID orderId, String orderNumber,
                          @Schema(allowableValues = {"SETTLEMENT", "REDUCTION", "FAILURE_TERMINATION",
                                  "FEE_CANCELLED"}) String sourceKind,
                          @Schema(description = "What it is owed for, as read: the settlement's kind, REDUCTION, "
                                  + "FAILURE_TERMINATION or FEE_CANCELLED (GT-44: paid on a redelivery fee cancelled "
                                  + "with its decision)", allowableValues = {"ORDER_CANCELLED", "REMAINDER_CLOSED",
                                  "GOODS_RETURNED", "SHIPMENT_RETURNED", "REDUCTION", "FAILURE_TERMINATION",
                                  "FEE_CANCELLED"})
                          String sourceLabel,
                          @Schema(description = "The settlement, the reduction, the failure case terminated, or the "
                                  + "fee item (FAILED_TRIP_FEE installment) cancelled")
                          UUID sourceId,
                          @Schema(nullable = true, description = "FAILURE_TERMINATION, FEE_CANCELLED: the delivery "
                                  + "failure case") UUID failureCaseId,
                          BigDecimal amount,
                          @Schema(nullable = true, description = "null: not chosen yet - a refund (TT-11)",
                                  allowableValues = {"REFUND", "CREDIT"}) String choice,
                          @Schema(nullable = true, description = "Who recorded the choice: SALES, or the customer on "
                                  + "the portal (the customer's own)") String choiceSource,
                          @Schema(nullable = true) Instant chosenAt,
                          @Schema(nullable = true, description = "Staff only") String chosenByName,
                          @Schema(nullable = true) UUID creditId,
                          @Schema(nullable = true) String creditCode,
                          @Schema(nullable = true, description = "What was kept as the credit (TT-19: at most what "
                                  + "was still to refund)") BigDecimal creditedAmount,
                          @Schema(description = "Its reduction was reversed before 14/12/2026: no longer owed (a "
                                  + "reduction is final since, GT-43)") boolean cancelled,
                          Instant createdAt,
                          @Schema(description = "Whether CREDIT may be chosen now") boolean canChooseCredit,
                          long version) {
    }

    /** A credit in a list, or on the order it came from. */
    @Schema(name = "CustomerCreditSummaryItem")
    public record CreditSummary(UUID creditId, String code, BigDecimal amount, BigDecimal usedAmount,
                                BigDecimal refundedAmount, BigDecimal remaining,
                                @Schema(allowableValues = {"OPEN", "USED", "REFUNDED"}) String status,
                                Instant createdAt,
                                @Schema(description = "For the change of mind (refund-conversion)") long version) {
    }

    /** A customer credit (15 §5.6). */
    @Schema(name = "CustomerCredit")
    public record Credit(UUID creditId, String code, UUID customerId,
                         @Schema(nullable = true) String customerName, @Schema(nullable = true) String customerCode,
                         UUID sourceOrderId, String sourceOrderNumber,
                         @Schema(allowableValues = {"SETTLEMENT", "REDUCTION", "FAILURE_TERMINATION", "FEE_CANCELLED"})
                         String sourceKind,
                         @Schema(nullable = true, description = "As CustomerPayable.sourceLabel; null in lists")
                         String sourceLabel,
                         UUID payableId, String currency, BigDecimal amount, BigDecimal usedAmount,
                         @Schema(description = "Turned back into a refund when the customer changed their mind")
                         BigDecimal refundedAmount,
                         BigDecimal remaining,
                         @Schema(allowableValues = {"OPEN", "USED", "REFUNDED"}) String status,
                         Instant createdAt, @Schema(nullable = true) String createdByName,
                         @Schema(nullable = true) Instant refundedAt, @Schema(nullable = true) String refundedByName,
                         @Schema(nullable = true, description = "The offset receipts that used it; only on the "
                                 + "detail") List<Use> uses,
                         long version) {
    }

    /** One offset receipt that used a credit. */
    @Schema(name = "CustomerCreditUse")
    public record Use(UUID receiptId, @Schema(allowableValues = {"RECORDED", "VOIDED"}) String receiptStatus,
                      UUID installmentId, UUID orderId, String orderNumber, String contractNumber, int installmentSeq,
                      String installmentName, BigDecimal amount, Instant recordedAt,
                      @Schema(nullable = true) Instant voidedAt) {
    }

    /** What is left of a customer's credits. */
    @Schema(name = "CustomerCreditTotals")
    public record Totals(UUID customerId, String currency, int openCount, BigDecimal remaining) {
    }

    /** The customer's choice for one payable. */
    public record ChoiceRequest(
            @Schema(allowableValues = {"REFUND", "CREDIT"}) @NotBlank(message = "choice is required") String choice,
            @NotNull(message = "version is required") Long version,
            @Size(max = 500, message = "note is at most 500 characters") String note) {
    }

    /** The customer changed their mind: the credit's rest becomes a refund. */
    public record RefundConversionRequest(
            @NotBlank(message = "reason is required") @Size(max = 500, message = "reason is at most 500 characters")
            String reason,
            @NotNull(message = "version is required") Long version) {
    }
}
