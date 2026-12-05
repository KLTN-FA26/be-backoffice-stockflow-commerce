package com.stockflow.payment.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.export.ExportResponses;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.customer.api.CustomerLabel;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.payment.internal.controller.dto.BankLedgerResponses;
import com.stockflow.payment.internal.controller.dto.EnterOpeningBalanceRequest;
import com.stockflow.payment.internal.domain.BankLedger;
import com.stockflow.payment.internal.domain.BankLedgerEntry;
import com.stockflow.payment.internal.domain.BankMatch;
import com.stockflow.payment.internal.domain.BankOpeningBalance;
import com.stockflow.payment.internal.service.BankLedgerExportService;
import com.stockflow.payment.internal.service.BankLedgerService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The bank ledger, "Sổ dòng tiền" (owner decision 2026-12-05): what the company's bank account did over a period, read
 * from the transactions SePay reported, with the balance after each, the checks against the bank statement, the receipts
 * recorded by hand that have no transfer behind them, and the Excel file of it. {@code payment-bank-ledger}, the
 * Accountant's and the System Admin's; scope ALL, the money is the business's.
 *
 * <p>The balance is not read from anywhere: the Accountant types the balance at the start of a day from the bank
 * statement ({@code PUT /openings/{day}}), and the ledger adds the bank's movements to it.</p>
 */
@RestController
@RequestMapping("/api/v1/bank-ledger")
@Tag(name = "Bank ledger", description = "The company bank account's movements, balance and checks")
@PermissionResource(code = PaymentResources.BANK_LEDGER, group = "Payment", label = "Bank ledger",
        route = "/payment/bank-ledger", apiPath = "/api/v1/bank-ledger",
        actions = {Action.VIEW_PAGE, Action.READ, Action.EXPORT, Action.UPDATE})
class BankLedgerController {

    private static final String PERIOD = "Asia/Ho_Chi_Minh days, both inclusive, at most 366; 400 VALIDATION_FAILED "
            + "for a missing end, an end before the start or a longer period";

    private final BankLedgerService ledgers;
    private final BankLedgerExportService exports;
    private final CustomerService customers;
    private final IdentityService identities;

    BankLedgerController(BankLedgerService ledgers, BankLedgerExportService exports, CustomerService customers,
                         IdentityService identities) {
        this.ledgers = ledgers;
        this.exports = exports;
        this.customers = customers;
        this.identities = identities;
    }

    @GetMapping
    @Operation(summary = "The bank ledger of a period: opening, in, out, closing, the match of every transaction and "
            + "four checks",
            description = "Needs payment-bank-ledger:READ. Rows newest first, each with the balance after it. opening "
                    + "is null when the Accountant typed no balance on or before the first day (closing and every "
                    + "row's balance are null then); the rows are listed all the same. At most 5,000 transactions a "
                    + "period (400 beyond). " + PERIOD)
    @RequiresPermission(resource = PaymentResources.BANK_LEDGER, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<BankLedgerResponses.Ledger> ledger(
            @Parameter(description = "First day") @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @Parameter(description = "Last day, inclusive") @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(response(ledgers.ledger(from, to)));
    }

    @GetMapping("/manual-receipts")
    @Operation(summary = "The receipts recorded by hand in the period, with no bank transaction behind them",
            description = "Needs payment-bank-ledger:READ. The list behind check 4 of the ledger: RECORDED receipts "
                    + "with a received day in the period, count and sum equal the check's. Open one through "
                    + "/payment-receipts/{receiptId}. " + PERIOD)
    @RequiresPermission(resource = PaymentResources.BANK_LEDGER, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<PageResponse<BankLedgerResponses.ManualReceipt>> manualReceipts(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        BankLedgerService.ManualReceipts found = ledgers.manualReceipts(from, to, page, size);
        Map<UUID, CustomerLabel> labels = customers.labels(found.rows().stream()
                .map(r -> r.customerId()).distinct().toList());
        Map<UUID, String> names = identities.displayNames(found.rows().stream().map(r -> r.recordedBy())
                .distinct().toList());
        List<BankLedgerResponses.ManualReceipt> rows = found.rows().stream().map(r -> {
            CustomerLabel label = labels.get(r.customerId());
            return new BankLedgerResponses.ManualReceipt(r.id(), r.reference(), r.receivedOn(), whole(r.amount()),
                    r.customerId(), label == null ? null : label.code(), label == null ? null : label.name(), r.note(),
                    r.recordedBy(), names.get(r.recordedBy()), r.recordedAt());
        }).toList();
        return ApiResponse.ok(PageResponse.of(rows, found.page(), found.size(), found.total()));
    }

    @GetMapping("/openings")
    @Operation(summary = "The balances the Accountant typed for the company account, the latest day first",
            description = "Needs payment-bank-ledger:READ. Empty when no company account is configured.")
    @RequiresPermission(resource = PaymentResources.BANK_LEDGER, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<List<BankLedgerResponses.OpeningBalance>> openings(@AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        List<BankOpeningBalance> found = ledgers.openings();
        Map<UUID, String> names = identities.displayNames(found.stream().map(BankOpeningBalance::enteredBy)
                .distinct().toList());
        return ApiResponse.ok(found.stream().map(b -> opening(b, names)).toList());
    }

    @PutMapping("/openings/{day}")
    @Operation(summary = "Type the bank balance at the start of a day, from the bank statement",
            description = "Needs payment-bank-ledger:UPDATE. One entry per day: typing a day again replaces it, and "
                    + "keeps who and when. version: null for a day nobody typed yet, else the version you saw; 409 "
                    + "OPTIMISTIC_LOCK when it is not the entry's now. 400 VALIDATION_FAILED for a day after today, a "
                    + "balance that is not whole dong or a note over 500 characters; 409 "
                    + "BANK_LEDGER_ACCOUNT_NOT_CONFIGURED without a company account.")
    @RequiresPermission(resource = PaymentResources.BANK_LEDGER, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<BankLedgerResponses.OpeningBalance> enterOpening(
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate day,
            @Valid @RequestBody EnterOpeningBalanceRequest request,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        BankOpeningBalance saved = ledgers.enterOpening(day, request.balance(), request.note(), request.version(),
                user.userId());
        return ApiResponse.ok(opening(saved, identities.displayNames(List.of(saved.enteredBy()))));
    }

    /** The ledger of the period as an Excel file; audited as an EXPORT with its period. */
    @GetMapping("/export")
    @Operation(summary = "The bank ledger of a period as XLSX, oldest first, between its opening and closing balance",
            description = "Needs payment-bank-ledger:EXPORT. Columns: time, SePay id, transfer content, bank, bank "
                    + "reference, customer / document, in, out, balance, match. Money is a number. " + PERIOD)
    @RequiresPermission(resource = PaymentResources.BANK_LEDGER, action = Action.EXPORT, scope = DataScope.ALL)
    public ResponseEntity<byte[]> export(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ExportResponses.xlsx(exports.export(from, to));
    }

    // ---- mapping ----------------------------------------------------------------------------------------------------

    /** One read each for the customers' labels and the typist's name; money as whole dong. */
    private BankLedgerResponses.Ledger response(BankLedgerService.LedgerView view) {
        BankLedger ledger = view.ledger();
        Map<UUID, CustomerLabel> labels = customers.labels(ledger.rowsNewestFirst().stream()
                .map(row -> row.entry().customerId()).filter(Objects::nonNull).distinct().toList());
        BankOpeningBalance.Opening o = ledger.opening();
        BankLedgerResponses.Opening opening = o == null ? null : new BankLedgerResponses.Opening(whole(o.balance()),
                o.source().name(), o.enteredOn(), o.enteredBy(),
                identities.displayNames(List.of(o.enteredBy())).get(o.enteredBy()), o.enteredAt(), o.note(),
                whole(o.sepayBalance()));
        List<BankLedgerResponses.Row> rows = new ArrayList<>(ledger.rowsOldestFirst().size());
        for (BankLedger.Row row : ledger.rowsNewestFirst()) {
            BankLedgerEntry e = row.entry();
            CustomerLabel label = e.customerId() == null ? null : labels.get(e.customerId());
            rows.add(new BankLedgerResponses.Row(e.id(), e.transactionAt(), e.providerTransactionId(), e.content(),
                    e.gateway(), e.bankReference(), e.subAccount(), e.direction().name(), whole(e.amount()),
                    whole(row.balance()), whole(e.sepayBalance()), e.match().name(), e.receiptId(),
                    e.receiptReference(), e.refundRecordId(), e.refundReference(), e.orderNumber(), e.customerId(),
                    label == null ? null : label.name()));
        }
        BankLedger.Checks c = ledger.checks();
        return new BankLedgerResponses.Ledger(new BankLedgerResponses.Account(view.account().accountNumber(),
                view.account().bankName()), ledger.from(), ledger.to(), opening, total(ledger.in()),
                total(ledger.out()), whole(ledger.closing()),
                new BankLedgerResponses.ByMatch(total(ledger.byMatch().get(BankMatch.MATCHED)),
                        total(ledger.byMatch().get(BankMatch.UNMATCHED)), total(ledger.byMatch().get(BankMatch.IGNORED)),
                        total(ledger.byMatch().get(BankMatch.REFUND_MATCHED))),
                rows, new BankLedgerResponses.Checks(
                        new BankLedgerResponses.BalanceMoves(c.balanceMoves().ok(), whole(c.balanceMoves().opening()),
                                whole(c.balanceMoves().in()), whole(c.balanceMoves().out()),
                                whole(c.balanceMoves().closing())),
                        new BankLedgerResponses.SepayBalance(c.sepayBalance().ok(), whole(c.sepayBalance().closing()),
                                whole(c.sepayBalance().sepay())),
                        new BankLedgerResponses.InByMatch(c.inByMatch().ok(), whole(c.inByMatch().in()),
                                whole(c.inByMatch().matched()), whole(c.inByMatch().unmatched()),
                                whole(c.inByMatch().ignored())),
                        new BankLedgerResponses.ManualReceipts(c.manualReceipts().count(),
                                whole(c.manualReceipts().amount()))));
    }

    private static BankLedgerResponses.MoneyCount total(BankLedger.Total total) {
        return new BankLedgerResponses.MoneyCount(whole(total.amount()), total.count());
    }

    private static BankLedgerResponses.OpeningBalance opening(BankOpeningBalance b, Map<UUID, String> names) {
        return new BankLedgerResponses.OpeningBalance(b.id(), b.balanceOn(), whole(b.balance()), b.note(),
                b.enteredBy(), names.get(b.enteredBy()), b.enteredAt(), b.version());
    }

    /** Dong has no minor unit: {@code 1204500000.0000} is written {@code 1204500000}; a null stays null. */
    private static BigDecimal whole(BigDecimal money) {
        if (money == null) {
            return null;
        }
        BigDecimal stripped = money.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
    }
}
