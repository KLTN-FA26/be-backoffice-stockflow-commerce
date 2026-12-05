package com.stockflow.reporting.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.export.ExportFile;
import com.stockflow.common.export.XlsxTable;
import com.stockflow.common.export.XlsxTable.Column;
import com.stockflow.common.export.XlsxTable.Kind;
import com.stockflow.common.persistence.Pages;
import com.stockflow.customer.api.CustomerSummaries;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.payment.api.AccountingReadModel;
import com.stockflow.payment.api.AccountingReadModel.DebtEvent;
import com.stockflow.payment.api.AccountingReadModel.Forecast;
import com.stockflow.payment.api.AccountingReadModel.PaidLine;
import com.stockflow.reporting.internal.domain.AccountingLedger;
import com.stockflow.reporting.internal.domain.ReceivableLine;
import com.stockflow.reporting.internal.domain.ReceivableTotals;
import com.stockflow.reporting.internal.domain.ReportPeriod;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Read-only accounting reports; JSON and XLSX share the filtered, ordered rows and currency totals. */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class AccountingReportService {
    public static final List<String> LEDGER_NOTES = List.of(
            "K3 scope: reached signing, after-delivery and fee debt; before-delivery payments are informational.",
            "Prepayments reduce debt when reached. Settlements/refunds are informational; reductions and fees change debt.",
            "Historical balances use retained milestone dates. Withdrawn/redated milestones have no complete event history; their original dates cannot be reconstructed.",
            "Undated evidence is disclosed separately and is not assigned an invented date.");

    public record MoneyTotal(String currency, long recordedCount, BigDecimal recordedAmount) { }
    public record ReceiptRow(UUID id, LocalDate receivedOn, String reference, UUID customerId, String customerCode,
                             String customerName, BigDecimal amount, String currency, String source, String sepayId,
                             String bankReference, List<PaidLine> lines, UUID recordedBy, String recordedByName,
                             String status, Instant voidedAt) { }
    public record ReceiptsBook(LocalDate from, LocalDate to, PageResponse<ReceiptRow> rows,
                               List<MoneyTotal> totals) { }
    public record AgeingRow(UUID customerId, String customerCode, String customerName, String currency,
                           BigDecimal notYetDue, BigDecimal overdue1To30, BigDecimal overdue31To60,
                           BigDecimal overdue61To90, BigDecimal overdueOver90, BigDecimal signingUnpaid,
                           BigDecimal signingOverdue, BigDecimal totalOwed) { }
    public record AgeingReport(LocalDate asOf, PageResponse<AgeingRow> rows, List<AgeingRow> totals) { }
    public record LedgerReport(UUID customerId, String customerCode, String customerName, LocalDate from, LocalDate to,
                               PageResponse<AccountingLedger.Row> rows, List<AccountingLedger.Balance> balances,
                               List<DebtEvent> undatedEvidence, List<String> notes) { }
    public record DueCounts(long dueIncludingOverdue, long overdueSubset) { }
    public record CashFlow(String currency, BigDecimal collected, long collectedCount, BigDecimal expectedNext7Days,
                           BigDecimal expectedNext30Days, BigDecimal beforeDeliveryWaiting, DueCounts dueCounts,
                           BigDecimal periodEndTotalOwed, BigDecimal reachedInPeriod, BigDecimal dso) { }
    public record Home(LocalDate from, LocalDate to, LocalDate asOf, List<CashFlow> cashFlow,
                       List<ReceivableTotals> overdueBuckets, List<String> notes) { }

    private final AccountingReadModel payments;
    private final ReceivablesReportService receivables;
    private final CustomerSummaries customers;
    private final IdentityService identities;

    AccountingReportService(AccountingReadModel payments, ReceivablesReportService receivables,
                            CustomerSummaries customers, IdentityService identities) {
        this.payments = payments;
        this.receivables = receivables;
        this.customers = customers;
        this.identities = identities;
    }

    /**
     * DSO = receivables (K3 total owed) at period end / gross amount reached in the period * inclusive period days.
     * The reached denominator includes signing, delivered and fee charges in the same K3 scope; no invoice is added
     * again. Zero denominator returns null. Forecasts/counts/ageing are current, with a separate asOf date.
     */
    public Home home(LocalDate from, LocalDate to) {
        LocalDate today = payments.today();
        ReportPeriod period = period(from, to);
        var collected = totals(payments.receipts(period.from(), period.to(), null, "RECORDED").stream()
                .map(r -> new ReceiptRow(r.id(), r.receivedOn(), r.reference(), r.customerId(), null, null, r.amount(),
                        r.currency(), r.source(), r.sepayId(), r.bankReference(), r.lines(), r.recordedBy(), null,
                        r.status(), r.voidedAt())).toList());
        var forecast = payments.forecast(today);
        var buckets = receivables.report(null, false, 0, 1, null).totals();
        var events = payments.debtEvents(null);
        var balances = AccountingLedger.project(events, period.from(), period.to()).balances();
        TreeSet<String> currencies = new TreeSet<>();
        currencies.add("VND");
        collected.forEach(r -> currencies.add(r.currency()));
        forecast.forEach(r -> currencies.add(r.currency()));
        buckets.forEach(r -> currencies.add(r.currency()));
        balances.forEach(r -> currencies.add(r.currency()));
        List<CashFlow> flow = currencies.stream().map(currency -> {
            var paid = collected.stream().filter(r -> currency.equals(r.currency())).findFirst()
                    .orElse(new MoneyTotal(currency, 0, BigDecimal.ZERO));
            var due = forecast.stream().filter(r -> currency.equals(r.currency())).findFirst()
                    .orElse(new Forecast(currency, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0, 0));
            BigDecimal end = period.to().equals(today)
                    ? buckets.stream().filter(r -> currency.equals(r.currency())).map(ReceivableTotals::totalOwed)
                    .reduce(BigDecimal.ZERO, BigDecimal::add)
                    : balances.stream().filter(r -> currency.equals(r.currency())).map(AccountingLedger.Balance::closing)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal reached = AccountingLedger.reached(events, currency, period.from(), period.to());
            return new CashFlow(currency, paid.recordedAmount(), paid.recordedCount(), due.next7Days(),
                    due.next30Days(), due.beforeDeliveryWaiting(),
                    new DueCounts(due.dueIncludingOverdueCount(), due.overdueCount()), end, reached,
                    dso(end, reached, period.days()));
        }).toList();
        return new Home(period.from(), period.to(), today, flow, buckets, LEDGER_NOTES);
    }

    static BigDecimal dso(BigDecimal owed, BigDecimal reached, long days) {
        return reached.signum() == 0 ? null
                : owed.multiply(BigDecimal.valueOf(days)).divide(reached, 4, RoundingMode.HALF_UP);
    }

    public ReceiptsBook receipts(LocalDate from, LocalDate to, UUID customerId, String status, int page, int size) {
        Pages.of(page, size);
        ReportPeriod period = period(from, to);
        List<ReceiptRow> rows = receiptRows(period, customerId, status);
        return new ReceiptsBook(period.from(), period.to(), page(rows, page, size), totals(rows));
    }

    public ExportFile receiptsExport(LocalDate from, LocalDate to, UUID customerId, String status) {
        ReportPeriod period = period(from, to);
        List<ReceiptRow> rows = new ArrayList<>(receiptRows(period, customerId, status));
        for (MoneyTotal total : totals(rows)) {
            rows.add(new ReceiptRow(null, null, "TOTAL", null, null, null, total.recordedAmount(), total.currency(),
                    null, null, null, List.of(), null, null, "RECORDED", null));
        }
        List<Column<ReceiptRow>> columns = List.of(
                new Column<>("Ngày thu", Kind.DATE, ReceiptRow::receivedOn),
                new Column<>("Số phiếu thu", Kind.TEXT, ReceiptRow::reference),
                new Column<>("Mã khách", Kind.TEXT, ReceiptRow::customerCode),
                new Column<>("Khách hàng", Kind.TEXT, ReceiptRow::customerName),
                new Column<>("Số tiền", Kind.MONEY, ReceiptRow::amount),
                new Column<>("Tiền tệ", Kind.TEXT, ReceiptRow::currency),
                new Column<>("Nguồn", Kind.TEXT, ReceiptRow::source),
                new Column<>("SePay ID", Kind.TEXT, ReceiptRow::sepayId),
                new Column<>("Tham chiếu ngân hàng", Kind.TEXT, ReceiptRow::bankReference),
                new Column<>("Đợt", Kind.TEXT, r -> paidLines(r, l -> Integer.toString(l.seq()))),
                new Column<>("Tên đợt", Kind.TEXT, r -> paidLines(r, PaidLine::name)),
                new Column<>("Hợp đồng", Kind.TEXT, r -> paidLines(r, PaidLine::contractNumber)),
                new Column<>("Đơn hàng", Kind.TEXT, r -> paidLines(r, PaidLine::orderNumber)),
                new Column<>("Người ghi nhận", Kind.TEXT, ReceiptRow::recordedByName),
                new Column<>("Trạng thái", Kind.TEXT, ReceiptRow::status),
                new Column<>("Ngày hủy", Kind.DATETIME, ReceiptRow::voidedAt));
        return file("receipts-book", period, columns, rows);
    }

    public AgeingReport ageing(UUID customerId, int page, int size) {
        Pages.of(page, size);
        var rows = receivables.accountingAgeing(customerId);
        return new AgeingReport(payments.today(), page(rows.stream().map(AccountingReportService::ageingRow).toList(),
                page, size), ageingTotals(rows));
    }

    public ExportFile ageingExport(UUID customerId) {
        var source = receivables.accountingAgeing(customerId);
        List<AgeingRow> rows = new ArrayList<>(source.stream().map(AccountingReportService::ageingRow).toList());
        rows.addAll(ageingTotals(source));
        List<Column<AgeingRow>> columns = List.of(
                new Column<>("Mã khách", Kind.TEXT, AgeingRow::customerCode),
                new Column<>("Khách hàng", Kind.TEXT, AgeingRow::customerName),
                new Column<>("Tiền tệ", Kind.TEXT, AgeingRow::currency),
                new Column<>("Chưa quá hạn", Kind.MONEY, AgeingRow::notYetDue),
                new Column<>("Quá hạn 1-30 ngày", Kind.MONEY, AgeingRow::overdue1To30),
                new Column<>("Quá hạn 31-60 ngày", Kind.MONEY, AgeingRow::overdue31To60),
                new Column<>("Quá hạn 61-90 ngày", Kind.MONEY, AgeingRow::overdue61To90),
                new Column<>("Quá hạn trên 90 ngày", Kind.MONEY, AgeingRow::overdueOver90),
                new Column<>("Nợ đợt ký", Kind.MONEY, AgeingRow::signingUnpaid),
                new Column<>("Quá hạn đợt ký", Kind.MONEY, AgeingRow::signingOverdue),
                new Column<>("Tổng khách đang nợ", Kind.MONEY, AgeingRow::totalOwed));
        LocalDate today = payments.today();
        return file("ageing", new ReportPeriod(today, today), columns, rows);
    }

    public LedgerReport ledger(UUID customerId, LocalDate from, LocalDate to, int page, int size) {
        Pages.of(page, size);
        CustomerSummary customer = customer(customerId);
        ReportPeriod period = period(from, to);
        var result = AccountingLedger.project(payments.debtEvents(customerId), period.from(), period.to());
        return new LedgerReport(customerId, customer.code(), customer.fullName(), period.from(), period.to(),
                page(result.rows(), page, size), result.balances(), result.undatedEvidence(), LEDGER_NOTES);
    }

    public ExportFile ledgerExport(UUID customerId, LocalDate from, LocalDate to) {
        CustomerSummary customer = customer(customerId);
        ReportPeriod period = period(from, to);
        var result = AccountingLedger.project(payments.debtEvents(customerId), period.from(), period.to());
        List<LedgerLine> rows = new ArrayList<>();
        result.balances().forEach(b -> rows.add(LedgerLine.balance("OPENING", period.from(), b.currency(), b.opening())));
        result.rows().forEach(r -> rows.add(LedgerLine.of(r.evidence(), r.debit(), r.credit(), r.runningBalance())));
        result.undatedEvidence().forEach(e -> rows.add(LedgerLine.of(e, BigDecimal.ZERO, BigDecimal.ZERO, null)));
        result.balances().forEach(b -> rows.add(LedgerLine.balance("CLOSING", period.to(), b.currency(), b.closing())));
        List<Column<LedgerLine>> columns = List.of(
                new Column<>("Ngày", Kind.DATE, LedgerLine::date),
                new Column<>("Loại", Kind.TEXT, LedgerLine::kind),
                new Column<>("Tên đợt", Kind.TEXT, LedgerLine::name),
                new Column<>("Tham chiếu", Kind.TEXT, LedgerLine::reference),
                new Column<>("Hợp đồng", Kind.TEXT, LedgerLine::contractNumber),
                new Column<>("Đơn hàng", Kind.TEXT, LedgerLine::orderNumber),
                new Column<>("Đợt", Kind.INTEGER, LedgerLine::seq),
                new Column<>("Tiền tệ", Kind.TEXT, LedgerLine::currency),
                new Column<>("Số tiền chứng từ", Kind.MONEY, LedgerLine::amount),
                new Column<>("Phát sinh nợ", Kind.MONEY, LedgerLine::debit),
                new Column<>("Phát sinh có", Kind.MONEY, LedgerLine::credit),
                new Column<>("Dư nợ", Kind.MONEY, LedgerLine::balance),
                new Column<>("Ghi chú", Kind.TEXT, LedgerLine::note));
        return new ExportFile("customer-ledger.xlsx", XlsxTable.write("Customer ledger",
                List.of(customer.code() + " - " + customer.fullName(), period.from() + " / " + period.to(),
                        String.join(" ", LEDGER_NOTES)), columns, rows));
    }

    /**
     * One row of the ledger workbook: a movement, an undated piece of evidence (no balance), or the opening / closing
     * balance of one currency (kind OPENING / CLOSING, dated the period's first / last day, debit and credit empty).
     */
    record LedgerLine(LocalDate date, String kind, String name, String reference, String contractNumber,
                      String orderNumber, Integer seq, String currency, BigDecimal amount, BigDecimal debit,
                      BigDecimal credit, BigDecimal balance, String note) {

        static LedgerLine of(DebtEvent e, BigDecimal debit, BigDecimal credit, BigDecimal balance) {
            return new LedgerLine(e.date(), e.kind().name(), e.name(), e.reference(), e.contractNumber(),
                    e.orderNumber(), e.seq(), e.currency(), e.amount(), debit, credit, balance, e.note());
        }

        static LedgerLine balance(String kind, LocalDate day, String currency, BigDecimal balance) {
            return new LedgerLine(day, kind, null, null, null, null, null, currency, null, null, null, balance, null);
        }
    }

    private ReportPeriod period(LocalDate from, LocalDate to) {
        LocalDate today = payments.today();
        LocalDate end = to == null ? today : to;
        ReportPeriod period = new ReportPeriod(from == null ? end.withDayOfMonth(1) : from, end);
        if (end.isAfter(today)) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Period ends after today");
        return period;
    }

    private CustomerSummary customer(UUID customerId) {
        if (customerId == null) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A customer is required");
        var customer = customers.summariesOf(List.of(customerId)).get(customerId);
        if (customer == null) throw new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND);
        return customer;
    }

    private List<ReceiptRow> receiptRows(ReportPeriod period, UUID customerId, String status) {
        if (customerId != null) customer(customerId);
        if (status != null && !List.of("RECORDED", "VOIDED").contains(status)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Status must be RECORDED or VOIDED");
        }
        var source = payments.receipts(period.from(), period.to(), customerId, status);
        var names = customers.summariesOf(source.stream().map(AccountingReadModel.Receipt::customerId).distinct().toList());
        var recorders = identities.displayNames(source.stream().map(AccountingReadModel.Receipt::recordedBy).distinct().toList());
        return source.stream().map(r -> {
            var customer = names.get(r.customerId());
            return new ReceiptRow(r.id(), r.receivedOn(), r.reference(), r.customerId(),
                    customer == null ? null : customer.code(), customer == null ? null : customer.fullName(),
                    r.amount(), r.currency(), r.source(), r.sepayId(), r.bankReference(), r.lines(), r.recordedBy(),
                    recorders.get(r.recordedBy()), r.status(), r.voidedAt());
        }).toList();
    }

    private static List<MoneyTotal> totals(List<ReceiptRow> rows) {
        Map<String, List<ReceiptRow>> grouped = rows.stream().collect(Collectors.groupingBy(ReceiptRow::currency,
                TreeMap::new, Collectors.toList()));
        return grouped.entrySet().stream().map(e -> {
            var recorded = e.getValue().stream().filter(r -> "RECORDED".equals(r.status())).toList();
            return new MoneyTotal(e.getKey(), recorded.size(), recorded.stream().map(ReceiptRow::amount)
                    .reduce(BigDecimal.ZERO, BigDecimal::add));
        }).toList();
    }

    private static AgeingRow ageingRow(ReceivableLine r) {
        return new AgeingRow(r.customerId(), r.customerCode(), r.customerName(), r.currency(), r.notYetDue(),
                r.overdue1To30(), r.overdue31To60(), r.overdue61To90(), r.overdueOver90(), r.signingUnpaid(),
                r.signingOverdue(), r.totalOwed());
    }

    private static List<AgeingRow> ageingTotals(List<ReceivableLine> rows) {
        return ReceivableTotals.of(rows).stream().map(t -> new AgeingRow(null, "TOTAL", null, t.currency(),
                t.notYetDue(), t.overdue1To30(), t.overdue31To60(), t.overdue61To90(), t.overdueOver90(),
                t.signingUnpaid(), t.signingOverdue(), t.totalOwed())).toList();
    }

    private static String paidLines(ReceiptRow row, Function<PaidLine, String> value) {
        return row.lines().stream().map(value).collect(Collectors.joining("\n"));
    }

    private static <T> PageResponse<T> page(List<T> rows, int page, int size) {
        int start = (int) Math.min((long) page * size, rows.size());
        return PageResponse.of(rows.subList(start, Math.min(start + size, rows.size())), page, size, rows.size());
    }

    private static <T> ExportFile file(String name, ReportPeriod period, List<Column<T>> columns, List<T> rows) {
        return new ExportFile(name + ".xlsx", XlsxTable.write(name,
                List.of(name, period.from() + " / " + period.to()), columns, rows));
    }
}
