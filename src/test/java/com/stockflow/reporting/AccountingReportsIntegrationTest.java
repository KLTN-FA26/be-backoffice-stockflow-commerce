package com.stockflow.reporting;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.export.ExportFile;
import com.stockflow.common.id.Identifiers;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveCreditTermsCommand;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.payment.api.AccountingReadModel;
import com.stockflow.payment.api.Receivables;
import com.stockflow.payment.internal.domain.PaymentReceipt;
import com.stockflow.payment.internal.service.InstallmentService;
import com.stockflow.payment.internal.service.PaymentReceiptService;
import com.stockflow.reporting.internal.service.AccountingReportService;
import com.stockflow.reporting.internal.service.ReceivablesReportService;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Real demo trading history plus contracts/receipts created through the existing flow; no invented FK ids. */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class AccountingReportsIntegrationTest {
    /** V20261128000200's customer CPS, whose seed includes several age buckets. */
    private static final UUID DEMO_CUSTOMER = DemoData.demoId("demo:history:customer:CPS");
    @Autowired AccountingReportService reports;
    @Autowired ReceivablesReportService receivablesReport;
    @Autowired AccountingReadModel evidence;
    @Autowired Receivables receivables;
    @Autowired InstallmentService installments;
    @Autowired PaymentReceiptService receipts;
    @Autowired ApplicationContext context;
    @Autowired CustomerService customers;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager em;
    @Autowired TransactionTemplate tx;

    @Test
    void homeCollectionsForecastCountsAndDsoMatchRetainedDemoEvidenceAndBucketsAreIdentical() {
        LocalDate today = evidence.today();
        LocalDate from = today.minusDays(120);
        var home = reports.home(from, today);
        assertThat(home.overdueBuckets()).isEqualTo(receivablesReport.report(null, false, 0, 20, null).totals());
        var cash = home.cashFlow().stream().filter(r -> r.currency().equals("VND")).findFirst().orElseThrow();
        BigDecimal collected = jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount),0) FROM payment.payment_receipt
                 WHERE received_on BETWEEN ? AND ? AND status='RECORDED' AND currency='VND'
                """, BigDecimal.class, from, today);
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM payment.payment_receipt
                 WHERE received_on BETWEEN ? AND ? AND status='RECORDED' AND currency='VND'
                """, Long.class, from, today);
        assertThat(cash.collected()).isEqualByComparingTo(collected);
        assertThat(cash.collectedCount()).isEqualTo(count);
        assertThat(cash.expectedNext7Days()).isEqualByComparingTo(expected(today, today.plusDays(6)));
        assertThat(cash.expectedNext30Days()).isEqualByComparingTo(expected(today, today.plusDays(29)));
        Long due = jdbc.queryForObject("""
                SELECT COUNT(*) FROM payment.installment WHERE status NOT IN ('PAID','CANCELLED')
                  AND amount-paid_amount-reduced_amount > 0 AND reached_at IS NOT NULL AND due_date <= ?
                  AND currency='VND'
                """, Long.class, today);
        assertThat(cash.dueCounts().dueIncludingOverdue()).isEqualTo(due);
        assertThat(cash.dueCounts().overdueSubset()).isLessThanOrEqualTo(due);
        BigDecimal reached = jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount),0) FROM payment.installment
                 WHERE CAST(reached_at AT TIME ZONE 'Asia/Ho_Chi_Minh' AS date) BETWEEN ? AND ?
                   AND milestone <> 'BEFORE_DELIVERY' AND currency='VND'
                """, BigDecimal.class, from, today);
        assertThat(cash.reachedInPeriod()).isEqualByComparingTo(reached);
        assertThat(cash.dso()).isEqualByComparingTo(cash.periodEndTotalOwed()
                .multiply(BigDecimal.valueOf(121)).divide(reached, 4, RoundingMode.HALF_UP));
    }

    @Test
    void demoLedgerOpeningPlusMovementsEqualsClosingAndK3WithIdenticalExcel() throws Exception {
        LocalDate today = evidence.today();
        LocalDate from = today.minusDays(45);
        var ledger = reports.ledger(DEMO_CUSTOMER, from, today, 0, 200);
        assertThat(ledger.rows().items()).isNotEmpty();
        var balance = ledger.balances().getFirst();
        assertThat(balance.opening().add(balance.debits()).subtract(balance.credits()))
                .isEqualByComparingTo(balance.closing());
        BigDecimal k3 = receivables.receivables(today, DEMO_CUSTOMER).stream()
                .map(com.stockflow.payment.api.CustomerReceivable::totalOwed).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(balance.closing()).isEqualByComparingTo(k3);
        BigDecimal movement = ledger.rows().items().stream().map(r -> r.debit().subtract(r.credit()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(balance.opening().add(movement)).isEqualByComparingTo(k3);
        try (var workbook = open(reports.ledgerExport(DEMO_CUSTOMER, from, today))) {
            var sheet = workbook.getSheetAt(0);
            assertThat(sheet.getLastRowNum() - 4).isEqualTo(ledger.rows().totalElements()
                    + ledger.balances().size() * 2 + ledger.undatedEvidence().size());
            assertThat(sheet.getRow(sheet.getLastRowNum()).getCell(11).getNumericCellValue())
                    .isEqualTo(k3.doubleValue());
            for (int i = 0; i < ledger.rows().items().size(); i++) {
                var row = sheet.getRow(6 + i);
                assertThat(DateUtil.isCellDateFormatted(row.getCell(0))).isTrue();
                assertThat(row.getCell(11).getNumericCellValue())
                        .isEqualTo(ledger.rows().items().get(i).runningBalance().doubleValue());
            }
        }
    }

    @Test
    void demoAgeingMatchesEveryReceivablesBucketAndExcelRowsAndTotals() throws Exception {
        var ageing = reports.ageing(DEMO_CUSTOMER, 0, 200);
        var original = receivablesReport.report(DEMO_CUSTOMER, false, 0, 200, null).rows().items().getFirst();
        var row = ageing.rows().items().getFirst();
        assertThat(row.notYetDue()).isEqualByComparingTo(original.notYetDue());
        assertThat(row.overdue1To30()).isEqualByComparingTo(original.overdue1To30());
        assertThat(row.overdue31To60()).isEqualByComparingTo(original.overdue31To60());
        assertThat(row.overdue61To90()).isEqualByComparingTo(original.overdue61To90());
        assertThat(row.overdueOver90()).isEqualByComparingTo(original.overdueOver90());
        assertThat(row.signingUnpaid()).isEqualByComparingTo(original.signingUnpaid());
        assertThat(row.signingOverdue()).isEqualByComparingTo(original.signingOverdue());
        assertThat(row.totalOwed()).isEqualByComparingTo(original.totalOwed());
        try (var workbook = open(reports.ageingExport(DEMO_CUSTOMER))) {
            var sheet = workbook.getSheetAt(0);
            assertThat(sheet.getLastRowNum() - 3).isEqualTo(ageing.rows().totalElements() + ageing.totals().size());
            assertThat(sheet.getRow(4).getCell(10).getNumericCellValue()).isEqualTo(row.totalOwed().doubleValue());
            assertThat(sheet.getRow(5).getCell(10).getNumericCellValue())
                    .isEqualTo(ageing.totals().getFirst().totalOwed().doubleValue());
        }
    }

    @Test
    void voidedReceiptIsVisibleButExcludedFromCollectionsAndBookTotalsAndExcel() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(em));
        UUID accountant = tx.execute(s -> ReferenceRows.user(em));
        var sku = CustomerSkuRows.issue(jdbc, tx, em, customer, 50);
        var signed = new ConfirmedOrders(context).signed(customer, ConfirmedOrders.Line.cartons(sku, 2, 1000));
        LocalDate today = evidence.today();
        var recorded = pay(customer, accountant, signed.seq(1), today, 20);
        var voided = pay(customer, accountant, signed.seq(1), today, 10);
        receipts.voidReceipt(new PaymentReceiptService.VoidReceiptCommand(voided.id(), "Wrong statement line",
                false, accountant));
        var book = reports.receipts(today, today, customer, null, 0, 1);
        assertThat(book.rows().totalElements()).isEqualTo(2);
        assertThat(book.totals().getFirst().recordedCount()).isEqualTo(1);
        assertThat(book.totals().getFirst().recordedAmount()).isEqualByComparingTo("20");
        var voidRows = reports.receipts(today, today, customer, "VOIDED", 0, 20);
        assertThat(voidRows.rows().items()).hasSize(1);
        assertThat(voidRows.rows().items().getFirst().id()).isEqualTo(voided.id());
        assertThat(voidRows.rows().items().getFirst().voidedAt()).isNotNull();
        assertThat(voidRows.totals().getFirst().recordedAmount()).isZero();
        try (var workbook = open(reports.receiptsExport(today, today, customer, null))) {
            var sheet = workbook.getSheetAt(0);
            assertThat(sheet.getLastRowNum() - 3).isEqualTo(3);
            assertThat(sheet.getRow(6).getCell(4).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(sheet.getRow(6).getCell(4).getNumericCellValue()).isEqualTo(20);
            var rows = reports.receipts(today, today, customer, null, 0, 20).rows().items();
            for (int i = 0; i < rows.size(); i++) {
                assertThat(sheet.getRow(4 + i).getCell(1).getStringCellValue()).isEqualTo(rows.get(i).reference());
                assertThat(sheet.getRow(4 + i).getCell(14).getStringCellValue()).isEqualTo(rows.get(i).status());
            }
        }
        assertThat(recorded.amount()).isEqualByComparingTo("20");
        var ledger = reports.ledger(customer, today, today, 0, 200);
        assertThat(ledger.rows().items()).anyMatch(r -> r.evidence().kind() == AccountingReadModel.DebtKind.RECEIPT_VOIDED
                && r.debit().compareTo(BigDecimal.TEN) == 0);
        assertThat(ledger.balances().getFirst().closing()).isEqualByComparingTo(
                receivables.receivables(today, customer).getFirst().totalOwed());
    }

    @Test
    void noReachedAmountInAnOldEmptyPeriodReturnsNullDso() {
        LocalDate day = LocalDate.of(1900, 1, 1);
        assertThat(reports.home(day, day).cashFlow()).allMatch(c -> c.dso() == null);
    }

    @Test
    void forecastIncludesWindowEndsAndSeparatesBeforeDeliveryWithoutDueDate() {
        UUID customer = tx.execute(s -> ReferenceRows.customer(em));
        UUID staff = tx.execute(s -> ReferenceRows.user(em));
        // An after-delivery installment is credit: accounting grants terms first, as in FullTruckloadOnCreditIntegrationTest.
        customers.saveCreditTerms(new SaveCreditTermsCommand(customer, new BigDecimal("20000000"), 30, "test terms",
                staff, null));
        var sku = CustomerSkuRows.issue(jdbc, tx, em, customer, 50);
        var orders = new ConfirmedOrders(context);
        var line = ConfirmedOrders.Line.cartons(sku, 2, 1000);
        var before = evidence.forecast(evidence.today()).stream().filter(f -> f.currency().equals("VND"))
                .findFirst().orElseThrow();
        var seven = orders.signed(customer, List.of(new SalesContracts.Installment("After", "AFTER_DELIVERY", null,
                new BigDecimal("100"), 6, null)), line);
        var thirty = orders.signed(customer, List.of(new SalesContracts.Installment("After", "AFTER_DELIVERY", null,
                new BigDecimal("100"), 29, null)), line);
        var outside = orders.signed(customer, List.of(new SalesContracts.Installment("After", "AFTER_DELIVERY", null,
                new BigDecimal("100"), 30, null)), line);
        var waiting = orders.signed(customer, List.of(new SalesContracts.Installment("Before", "BEFORE_DELIVERY", null,
                new BigDecimal("100"), null, null)), line);
        var instant = evidence.today().atTime(12, 0).atZone(BusinessCalendar.ZONE).toInstant();
        installments.delivered(seven.orderId(), instant, true);
        installments.delivered(thirty.orderId(), instant, true);
        installments.delivered(outside.orderId(), instant, true);
        var after = evidence.forecast(evidence.today()).stream().filter(f -> f.currency().equals("VND"))
                .findFirst().orElseThrow();
        assertThat(after.next7Days().subtract(before.next7Days())).isEqualByComparingTo(seven.total());
        assertThat(after.next30Days().subtract(before.next30Days()))
                .isEqualByComparingTo(seven.total().add(thirty.total()));
        assertThat(after.beforeDeliveryWaiting().subtract(before.beforeDeliveryWaiting()))
                .isEqualByComparingTo(waiting.total());
    }

    private BigDecimal expected(LocalDate from, LocalDate to) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount-paid_amount-reduced_amount),0) FROM payment.installment
                 WHERE status NOT IN ('PAID','CANCELLED') AND reached_at IS NOT NULL AND due_date BETWEEN ? AND ?
                   AND amount-paid_amount-reduced_amount > 0 AND currency='VND'
                """, BigDecimal.class, from, to);
    }

    private PaymentReceipt pay(UUID customer, UUID accountant, UUID installment, LocalDate day, long amount) {
        return receipts.record(new PaymentReceiptService.RecordReceiptCommand(customer, "K7-" + Identifiers.newId(),
                day, null, List.of(new PaymentReceipt.Payment(installment, BigDecimal.valueOf(amount))), accountant)).receipt();
    }

    private static XSSFWorkbook open(ExportFile file) throws Exception {
        return new XSSFWorkbook(new ByteArrayInputStream(file.content()));
    }
}
