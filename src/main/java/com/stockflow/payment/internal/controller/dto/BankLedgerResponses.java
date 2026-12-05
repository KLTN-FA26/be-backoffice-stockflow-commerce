package com.stockflow.payment.internal.controller.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The wire types of the bank ledger, "Sổ dòng tiền" (owner decision 2026-12-05). Money in VND, whole dong; days are
 * Asia/Ho_Chi_Minh business days.
 *
 * <p>Unlike most of the API a null is written out, not left out ({@code ALWAYS}): "no opening balance", "no SePay
 * balance" and "cannot be judged" are answers the screen reads, and a missing field would look like a field this
 * version does not have.</p>
 */
public final class BankLedgerResponses {

    private BankLedgerResponses() {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    @Schema(name = "BankLedgerAccount", description = "The company account the ledger is of; null parts when not configured")
    public record Account(String accountNumber, String bankName) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    @Schema(name = "BankLedgerMoneyCount")
    public record MoneyCount(BigDecimal amount, long count) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    @Schema(name = "BankLedgerOpening", description = "The balance at the start of the period")
    public record Opening(BigDecimal balance,
                          @Schema(allowableValues = {"ENTERED", "DERIVED"}, description = "ENTERED: typed for the "
                                  + "period's first day; DERIVED: typed for an earlier day and moved forward by the "
                                  + "bank's own movements since") String source,
                          LocalDate enteredOn, UUID enteredBy, String enteredByName, Instant enteredAt,
                          String note,
                          @Schema(nullable = true, description = "SePay's balance after the last transaction before "
                                  + "the period, to compare with; null when there is none or SePay sent none")
                          BigDecimal sepayBalance) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    @Schema(name = "BankLedgerByMatch", description = "Every transaction of the period under exactly one match")
    public record ByMatch(MoneyCount matched, MoneyCount unmatched, MoneyCount ignored, MoneyCount refundMatched) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    @Schema(name = "BankLedgerRow", description = "One bank transaction, with the balance after it")
    public record Row(UUID id, Instant transactionAt, String providerTransactionId, String content, String gateway,
                      String bankReference, String subAccount,
                      @Schema(allowableValues = {"IN", "OUT"}) String direction, BigDecimal amount,
                      @Schema(nullable = true, description = "The ledger's running balance after this row; null "
                              + "without an opening balance") BigDecimal balance,
                      @Schema(nullable = true, description = "SePay's own balance after this transaction") BigDecimal sepayBalance,
                      @Schema(allowableValues = {"MATCHED", "UNMATCHED", "REFUND_MATCHED", "IGNORED"}) String match,
                      UUID receiptId, String receiptReference, UUID refundRecordId, String refundReference,
                      String orderNumber, UUID customerId, String customerName) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    @Schema(name = "BankLedgerBalanceMoves", description = "Check 1: closing - opening = in - out. ok is null when "
            + "there is no opening balance")
    public record BalanceMoves(Boolean ok, BigDecimal opening, BigDecimal in, BigDecimal out, BigDecimal closing) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    @Schema(name = "BankLedgerSepayBalance", description = "Check 2: closing = SePay's balance after the period's last "
            + "transaction. ok is null when there is no opening balance or SePay sent no balance")
    public record SepayBalance(Boolean ok, BigDecimal closing, BigDecimal sepay) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    @Schema(name = "BankLedgerInByMatch", description = "Check 3: money in = matched + unmatched + ignored")
    public record InByMatch(boolean ok, BigDecimal in, BigDecimal matched, BigDecimal unmatched, BigDecimal ignored) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    @Schema(name = "BankLedgerManualReceipts", description = "Check 4: receipts recorded by hand in the period, no bank "
            + "transaction behind them (the list: GET /bank-ledger/manual-receipts)")
    public record ManualReceipts(long count, BigDecimal amount) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    @Schema(name = "BankLedgerChecks")
    public record Checks(BalanceMoves balanceMoves, SepayBalance sepayBalance, InByMatch inByMatch,
                         ManualReceipts manualReceipts) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    @Schema(name = "BankLedger", description = "The bank ledger of a period: opening, movements, closing, the checks and "
            + "the rows, the latest transaction first")
    public record Ledger(Account account, LocalDate from, LocalDate to,
                         @Schema(nullable = true, description = "null when no balance was typed on or before the "
                                 + "period's first day: then closing and every row's balance are null too")
                         Opening opening,
                         MoneyCount in, MoneyCount out, @Schema(nullable = true) BigDecimal closing, ByMatch byMatch,
                         List<Row> rows, Checks checks) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    @Schema(name = "BankLedgerManualReceipt", description = "A receipt the Accountant recorded by hand: no bank transaction")
    public record ManualReceipt(UUID receiptId, String reference, LocalDate receivedOn, BigDecimal amount,
                                UUID customerId, String customerCode, String customerName, String note,
                                UUID recordedBy, String recordedByName, Instant recordedAt) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    @Schema(name = "BankOpeningBalance", description = "The balance of the company account at the start of a day, as "
            + "the Accountant typed it from the bank statement")
    public record OpeningBalance(UUID id, LocalDate balanceOn, BigDecimal balance, String note, UUID enteredBy,
                                 String enteredByName, Instant enteredAt, long version) {
    }
}
