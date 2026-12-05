package com.stockflow.payment.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * A transfer the bank feed reported (credit plan 2026-11-26 part C), and what became of it.
 *
 * @param direction        IN (money into the account) or OUT (money out of it: matched to a refund record, never
 *                         assigned to installments)
 * @param status           RECEIVED (being handled), APPLIED (a receipt - or, going out, a refund record - was matched to
 *                         it), NEEDS_REVIEW (waits for the Accountant; going out: for a refund), IGNORED
 * @param reviewReason     why it waits, for the screen to translate: NO_INSTALLMENT_NAMED,
 *                         SEVERAL_INSTALLMENTS, INSTALLMENT_NOT_FOUND, NOT_PAYABLE, OVERPAYMENT, OTHER_ACCOUNT, REFUSED,
 *                         RECEIPT_VOIDED; NO_REFUND_MATCHED for money going out; null unless NEEDS_REVIEW
 * @param reviewNote       the detail, in English, as the system wrote it
 * @param customerId       the customer whose installment the content names, when it names one: to start the
 *                         assignment from
 * @param installmentId    the one installment the content names, when it names exactly one
 * @param receiptReference the statement reference a receipt from it carries: the bank's reference, or
 *                         {@code SEPAY-<id>} when the bank gave none
 * @param receiptId        the receipt recorded from it, once APPLIED (money in)
 * @param refundRecordId   the refund record it was matched to, once APPLIED (money out)
 * @param balanceAfter     the account's balance after it as SePay reports it; null when SePay sent none
 * @param automatic        APPLIED by the bank feed itself rather than assigned by the Accountant
 * @param gateway          the bank SePay names in what it sent ({@code gateway}); one transfer only, null in a list
 * @param raw              what SePay sent, as kept (owner decision 2026-12-05: every figure opens down to the bank's
 *                         own data); one transfer only, null in a list
 */
@Schema(description = "A bank transfer reported by the bank feed (SePay)")
public record BankTransactionResponse(
        UUID id,
        String direction,
        String provider,
        String source,
        String providerTransactionId,
        String accountNumber,
        BigDecimal amount,
        String currency,
        String content,
        String bankReference,
        String paymentCode,
        Instant transactionAt,
        Instant receivedAt,
        String status,
        String reviewReason,
        String reviewNote,
        UUID customerId,
        String customerCode,
        String customerName,
        UUID installmentId,
        String receiptReference,
        UUID receiptId,
        UUID refundRecordId,
        @Schema(nullable = true) BigDecimal balanceAfter,
        boolean automatic,
        Instant decidedAt,
        UUID reviewedBy,
        String reviewedByName,
        Instant reviewedAt,
        String ignoreReason,
        @Schema(nullable = true) String gateway,
        @Schema(nullable = true, description = "The JSON SePay sent, as kept") String raw
) {
}
