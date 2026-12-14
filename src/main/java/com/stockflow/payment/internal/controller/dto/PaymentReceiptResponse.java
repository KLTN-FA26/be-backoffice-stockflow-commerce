package com.stockflow.payment.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** A payment receipt (4B-6, kltn-docs 15 §5.3): as recorded, and its void when voided. */
@Schema(name = "PaymentReceipt")
public record PaymentReceiptResponse(UUID receiptId, UUID customerId,
                                     @Schema(description = "The customer's registered name; null when the customer "
                                             + "record is gone")
                                     String customerName,
                                     @Schema(description = "The code the customer is known by (tax code, or KH + 8 "
                                             + "characters of the id); null when the customer record is gone")
                                     String customerCode,
                                     String reference, LocalDate receivedOn,
                                     BigDecimal amount, String currency, String note,
                                     @Schema(allowableValues = {"RECORDED", "VOIDED"}) String status,
                                     UUID recordedBy, Instant recordedAt, UUID voidedBy, Instant voidedAt,
                                     String voidReason, List<Line> lines,
                                     @Schema(description = "R5-8: the display name of recordedBy; null when the "
                                             + "account is gone") String recordedByName,
                                     @Schema(description = "R5-8: the display name of voidedBy; null while not "
                                             + "voided") String voidedByName,
                                     @Schema(description = "WF-05 Q-20: whether a void of the receipt would be taken "
                                             + "now - the same rule POST /{receiptId}/void enforces, read without its "
                                             + "locks. On the receipt's detail, and on what recording or voiding it "
                                             + "returns; null on the list, which does not work it out per row. A void "
                                             + "that would leave a confirmed order short of its deposit is voidable: it "
                                             + "asks for holdOrders (409 PAYMENT_RECEIPT_VOID_NEEDS_HOLD)")
                                     Boolean voidable,
                                     @Schema(description = "WF-05 Q-20: why it is not voidable - the error code the "
                                             + "void would answer with (409): PAYMENT_RECEIPT_ALREADY_VOIDED, "
                                             + "PAYMENT_RECEIPT_VOID_NOT_ALLOWED (its order's money is settled), "
                                             + "PAYMENT_RECEIPT_VOID_AFTER_HANDOVER (it paid an installment on signing "
                                             + "or before delivery, and the goods it let go were handed over); null when "
                                             + "voidable, and on the list",
                                             allowableValues = {"PAYMENT_RECEIPT_ALREADY_VOIDED",
                                                     "PAYMENT_RECEIPT_VOID_NOT_ALLOWED",
                                                     "PAYMENT_RECEIPT_VOID_AFTER_HANDOVER"})
                                     String voidBlockedBy,
                                     @Schema(nullable = true, description = "The bank transfer (SePay) the receipt "
                                             + "was recorded from; null for one the accountant recorded by hand")
                                     BankTransfer bankTransaction,
                                     @Schema(description = "P8 (15 §4.2 step 6c): BANK - money through the bank, with "
                                             + "its statement reference; OFFSET - paid out of a customer credit "
                                             + "(customerCreditId), no reference, no bank transaction",
                                             allowableValues = {"BANK", "OFFSET"})
                                     String kind,
                                     @Schema(nullable = true, description = "OFFSET: the customer credit it used "
                                             + "(GET /api/v1/customer-credits/{id}); null for BANK")
                                     UUID customerCreditId) {

    /** Every field but the bank transfer: a receipt read without it. */
    public PaymentReceiptResponse(UUID receiptId, UUID customerId, String customerName, String customerCode,
                                  String reference, LocalDate receivedOn, BigDecimal amount, String currency,
                                  String note, String status, UUID recordedBy, Instant recordedAt, UUID voidedBy,
                                  Instant voidedAt, String voidReason, List<Line> lines, String recordedByName,
                                  String voidedByName, Boolean voidable, String voidBlockedBy) {
        this(receiptId, customerId, customerName, customerCode, reference, receivedOn, amount, currency, note, status,
                recordedBy, recordedAt, voidedBy, voidedAt, voidReason, lines, recordedByName, voidedByName, voidable,
                voidBlockedBy, null, "BANK", null);
    }

    /** The same receipt with the transfer it was recorded from (null: none). */
    public PaymentReceiptResponse withBankTransaction(BankTransfer transfer) {
        return new PaymentReceiptResponse(receiptId, customerId, customerName, customerCode, reference, receivedOn,
                amount, currency, note, status, recordedBy, recordedAt, voidedBy, voidedAt, voidReason, lines,
                recordedByName, voidedByName, voidable, voidBlockedBy, transfer, kind, customerCreditId);
    }

    /** P8: of its kind, and the credit an offset used. */
    public PaymentReceiptResponse withKind(String receiptKind, UUID creditId) {
        return new PaymentReceiptResponse(receiptId, customerId, customerName, customerCode, reference, receivedOn,
                amount, currency, note, status, recordedBy, recordedAt, voidedBy, voidedAt, voidReason, lines,
                recordedByName, voidedByName, voidable, voidBlockedBy, bankTransaction, receiptKind, creditId);
    }

    /**
     * The bank transfer a receipt was recorded from.
     *
     * @param id                    the transfer ({@code GET /api/v1/bank-transactions/{id}})
     * @param providerTransactionId SePay's id
     * @param gateway               the bank SePay names; null when none
     */
    public record BankTransfer(UUID id, String providerTransactionId, @Schema(nullable = true) String bankReference,
                               @Schema(nullable = true) String gateway, Instant transactionAt) {
    }

    /** One installment the receipt pays; the installment's facts are null when it cannot be read. */
    public record Line(UUID installmentId, BigDecimal amount, String contractNumber, UUID orderId, String orderNumber,
                       Integer seq, String name, String milestone) {
    }
}
