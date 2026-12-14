package com.stockflow.payment.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * One installment of a signed contract (4B-6, kltn-docs 15 §5.1); {@code receipts} only on the detail - for a customer,
 * the live ones only.
 */
@Schema(name = "Installment")
public record InstallmentResponse(UUID installmentId, UUID contractId,
                                  @Schema(example = "HD-20261108-000007-1") String contractNumber,
                                  UUID orderId, @Schema(example = "SO-20261108-000007") String orderNumber,
                                  UUID customerId,
                                  @Schema(description = "The customer's registered name, so staff who read the "
                                          + "installment see whose it is without the customer profile; null when the "
                                          + "customer record is gone")
                                  String customerName,
                                  @Schema(description = "The code the customer is known by (tax code, or KH + 8 "
                                          + "characters of the id); null when the customer record is gone",
                                          example = "0312345678")
                                  String customerCode,
                                  int seq, @Schema(example = "Thanh toán trước khi ký") String name,
                                  @Schema(description = "CANCELLATION_FEE: the part of a cancellation fee the "
                                          + "money collected did not cover (15 §4.6 step 18), paid like an installment. "
                                          + "ADDRESS_CHANGE_FEE: the shipping surcharge agreed when the delivery "
                                          + "address changed after signing, with its VAT, due with three days to pay; a whole "
                                          + "cancellation cancels what is unpaid of it. "
                                          + "FAILED_TRIP_FEE: the redelivery fee with its VAT, opened when goods "
                                          + "that came back are handed over again, due with three days to pay",
                                          allowableValues = {"ON_SIGNING", "BEFORE_DELIVERY", "AFTER_DELIVERY",
                                                  "CANCELLATION_FEE", "FAILED_TRIP_FEE", "ADDRESS_CHANGE_FEE"})
                                  String milestone,
                                  @Schema(description = "The delivery batch it is tied to (17 §4.5); null when none")
                                  Integer deliveryBatchSeq,
                                  BigDecimal amount, BigDecimal paidAmount,
                                  @Schema(description = "What closures of the rest took off it (15 §4.6 step 19)")
                                  BigDecimal reducedAmount, BigDecimal outstanding, String currency,
                                  @Schema(description = "Days after the milestone it falls due; null before delivery")
                                  Integer dueDays,
                                  @Schema(description = "When its milestone came; null while NOT_DUE")
                                  Instant reachedAt,
                                  @Schema(description = "Past it and not paid in full, it is overdue; null before "
                                          + "its milestone and for an installment paid before delivery")
                                  LocalDate dueDate,
                                  @Schema(description = "What the money and the milestone say. Overdue is not a "
                                          + "status: read `overdue`", allowableValues = {"NOT_DUE", "DUE",
                                          "PARTIALLY_PAID", "PAID", "CANCELLED"}) String status,
                                  @Schema(description = "Past its due day and still owing, today in the business "
                                          + "calendar. Worked out when read; an overdue installment paid in part is "
                                          + "PARTIALLY_PAID and overdue")
                                  boolean overdue,
                                  Instant paidAt, Instant cancelledAt,
                                  @Schema(description = "What the customer writes in the transfer: contract number + "
                                          + "installment (15 §4.2 step 5)", example = "HD-20261108-000007-1 DOT1")
                                  String transferReference,
                                  List<Receipt> receipts,
                                  @Schema(description = "R5-12: days past dueDate it is still owing, today in the "
                                          + "business calendar; 0 when not overdue")
                                  int daysOverdue,
                                  @Schema(description = "The delivery batch it is tied to (17 §4.5); null when none")
                                  UUID deliveryBatchId,
                                  @Schema(description = "When the batch it is tied to was delivered in full (its last "
                                          + "unit delivered, or closed after a delivery); null while it is not, and "
                                          + "when it is tied to none")
                                  Instant deliveryBatchDeliveredAt,
                                  @Schema(description = "Whether the batch it is tied to was closed (its order cancelled, "
                                          + "its rest closed, or completed) before it was delivered in full: with "
                                          + "deliveryBatchDeliveredAt null, nothing of it was ever delivered - read "
                                          + "\"Đợt giao N: đã đóng\", not \"chưa giao\"; null when tied to none")
                                  Boolean deliveryBatchClosed,
                                  @Schema(description = "Received in queued transfers with an unambiguous installment reference; not a receipt")
                                  BigDecimal receivedUnderReview,
                                  @Schema(description = "The live handover grant of the delivery batch it is tied to: "
                                          + "Sales let that batch leave before this installment is paid, so it no "
                                          + "longer holds the batch's handover back (it is still owed, reminded and "
                                          + "overdue as before). Null when no grant is live, when it is tied to no "
                                          + "batch, and on the customer's own views", nullable = true)
                                  UUID handoverGrantId,
                                  @Schema(description = "P8 (15 BR-38): ORIGINAL - split by the cartons received of its "
                                          + "batch's delivery with exceptions, due from that delivery; REMAINDER - the "
                                          + "\"phần còn lại\", not due (no dueDate) until the make-up delivery or the "
                                          + "reduction settles the batch; null - not split", nullable = true,
                                          allowableValues = {"ORIGINAL", "REMAINDER"})
                                  String splitRole,
                                  @Schema(description = "REMAINDER: the original it was split from; null otherwise",
                                          nullable = true)
                                  UUID parentInstallmentId,
                                  @Schema(description = "REMAINDER: the original's place in the plan (\"Đợt 2 - phần "
                                          + "còn lại\"); null otherwise", nullable = true)
                                  Integer parentSeq,
                                  @Schema(description = "P8 (15 BR-34, TT-6): HOLD_FOR_CUSTOMER - due from Sales' "
                                          + "decision to keep the goods of a failed delivery for the customer; null "
                                          + "otherwise", nullable = true, allowableValues = {"HOLD_FOR_CUSTOMER"})
                                  String dueBasis) {

    public InstallmentResponse withReceivedUnderReview(BigDecimal received) {
        return new InstallmentResponse(installmentId, contractId, contractNumber, orderId, orderNumber, customerId,
                customerName, customerCode, seq, name, milestone, deliveryBatchSeq, amount, paidAmount, reducedAmount,
                outstanding, currency, dueDays, reachedAt, dueDate, status, overdue, paidAt, cancelledAt,
                transferReference, receipts, daysOverdue, deliveryBatchId, deliveryBatchDeliveredAt,
                deliveryBatchClosed, received, handoverGrantId, splitRole, parentInstallmentId, parentSeq, dueBasis);
    }

    /** With the live grant of its batch, from {@code liveGrantByBatch} (batch id to grant id) read once per answer. */
    public InstallmentResponse withHandoverGrant(java.util.Map<UUID, UUID> liveGrantByBatch) {
        UUID grant = deliveryBatchId == null ? null : liveGrantByBatch.get(deliveryBatchId);
        return new InstallmentResponse(installmentId, contractId, contractNumber, orderId, orderNumber, customerId,
                customerName, customerCode, seq, name, milestone, deliveryBatchSeq, amount, paidAmount, reducedAmount,
                outstanding, currency, dueDays, reachedAt, dueDate, status, overdue, paidAt, cancelledAt,
                transferReference, receipts, daysOverdue, deliveryBatchId, deliveryBatchDeliveredAt,
                deliveryBatchClosed, receivedUnderReview, grant, splitRole, parentInstallmentId, parentSeq, dueBasis);
    }

    /** Without the delivery batch's id and delivery: a reader that does not show them. */
    public InstallmentResponse(UUID installmentId, UUID contractId, String contractNumber, UUID orderId,
                               String orderNumber, UUID customerId, String customerName, String customerCode, int seq,
                               String name, String milestone, Integer deliveryBatchSeq, BigDecimal amount,
                               BigDecimal paidAmount, BigDecimal reducedAmount, BigDecimal outstanding, String currency,
                               Integer dueDays, Instant reachedAt, LocalDate dueDate, String status, boolean overdue,
                               Instant paidAt, Instant cancelledAt, String transferReference, List<Receipt> receipts,
                               int daysOverdue) {
        this(installmentId, contractId, contractNumber, orderId, orderNumber, customerId, customerName, customerCode,
                seq, name, milestone, deliveryBatchSeq, amount, paidAmount, reducedAmount, outstanding, currency,
                dueDays, reachedAt, dueDate, status, overdue, paidAt, cancelledAt, transferReference, receipts,
                daysOverdue, null, null, null, BigDecimal.ZERO, null, null, null, null, null);
    }

    /** A receipt with a line paying it. */
    public record Receipt(UUID receiptId, String reference, LocalDate receivedOn, BigDecimal amount,
                          @Schema(allowableValues = {"RECORDED", "VOIDED"}) String status, Instant recordedAt) {
    }
}
