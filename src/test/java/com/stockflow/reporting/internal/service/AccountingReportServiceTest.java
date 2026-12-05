package com.stockflow.reporting.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.customer.api.CustomerSummaries;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.payment.api.AccountingReadModel;
import com.stockflow.payment.api.AccountingReadModel.DebtEvent;
import com.stockflow.payment.api.AccountingReadModel.DebtKind;
import com.stockflow.reporting.internal.domain.ReceivableLine;
import com.stockflow.reporting.internal.domain.ReceivableTotals;
import com.stockflow.support.DemoData;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AccountingReportServiceTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 5);
    private static final UUID CUSTOMER = DemoData.CUSTOMER_ID;
    private static final UUID ITEM = DemoData.demoId("accounting-unit:item");
    private static final UUID RECORDER = DemoData.demoId("accounting-unit:recorder");
    private final AccountingReadModel payments = mock(AccountingReadModel.class);
    private final ReceivablesReportService receivables = mock(ReceivablesReportService.class);
    private final CustomerSummaries customers = mock(CustomerSummaries.class);
    private final IdentityService identities = mock(IdentityService.class);
    private AccountingReportService service;
    private List<ReceivableLine> ageing;

    @BeforeEach
    void setUp() {
        service = new AccountingReportService(payments, receivables, customers, identities);
        when(payments.today()).thenReturn(TODAY);
        var z = BigDecimal.ZERO;
        ageing = List.of(new ReceivableLine(CUSTOMER, "KH", "Demo", "VND", money(80), money(30), money(20),
                money(10), money(5), money(15), z, money(10), null, null, TODAY.minusDays(100), 5, money(20)));
        var totals = ReceivableTotals.of(ageing);
        when(receivables.report(null, false, 0, 1, null)).thenReturn(
                new ReceivablesReportService.ReceivablesReport(TODAY, PageResponse.of(ageing, 0, 1, 1), totals));
        when(receivables.accountingAgeing(CUSTOMER)).thenReturn(ageing);
        when(customers.summariesOf(any())).thenReturn(Map.of(CUSTOMER, new CustomerSummary(CUSTOMER, null,
                "Demo", null, null, "123", null, "ACTIVE", 0, Instant.EPOCH)));
        when(identities.displayNames(any())).thenReturn(Map.of(RECORDER, "Accountant"));
        when(payments.debtEvents(any())).thenReturn(List.of(charge(TODAY.minusDays(2), 200)));
        when(payments.forecast(TODAY)).thenReturn(List.of(new AccountingReadModel.Forecast("VND", money(30),
                money(70), money(40), 65, 38)));
        when(payments.receipts(any(), any(), any(), any())).thenReturn(List.of());
    }

    @Test
    void homeReusesBucketsAndDenominatorAndNestsDueCounts() {
        var home = service.home(null, null);
        assertThat(home.from()).isEqualTo(TODAY.withDayOfMonth(1));
        assertThat(home.overdueBuckets()).isEqualTo(ReceivableTotals.of(ageing));
        var cash = home.cashFlow().getFirst();
        assertThat(cash.expectedNext7Days()).isEqualByComparingTo("30");
        assertThat(cash.expectedNext30Days()).isEqualByComparingTo("70");
        assertThat(cash.beforeDeliveryWaiting()).isEqualByComparingTo("40");
        assertThat(cash.dueCounts()).isEqualTo(new AccountingReportService.DueCounts(65, 38));
        assertThat(cash.periodEndTotalOwed()).isEqualByComparingTo("100");
        assertThat(cash.reachedInPeriod()).isEqualByComparingTo("200");
        assertThat(cash.dso()).isEqualByComparingTo("2.5");
        when(payments.debtEvents(null)).thenReturn(List.of());
        assertThat(service.home(null, null).cashFlow().getFirst().dso()).isNull();
    }

    @Test
    void receiptsWholeFilterTotalsIgnoreVoidedAndWorkbookKeepsSameRowsAndNumericTotal() throws Exception {
        var one = receipt("A", "RECORDED", 30);
        var voided = receipt("B", "VOIDED", 70);
        when(payments.receipts(TODAY, TODAY, CUSTOMER, null)).thenReturn(List.of(one, voided));
        var json = service.receipts(TODAY, TODAY, CUSTOMER, null, 0, 1);
        assertThat(json.rows().totalElements()).isEqualTo(2);
        assertThat(json.totals().getFirst().recordedCount()).isEqualTo(1);
        assertThat(json.totals().getFirst().recordedAmount()).isEqualByComparingTo("30");
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(
                service.receiptsExport(TODAY, TODAY, CUSTOMER, null).content()))) {
            var sheet = workbook.getSheetAt(0);
            int header = 3;
            assertThat(sheet.getLastRowNum() - header).isEqualTo(json.rows().totalElements() + 1);
            assertThat(sheet.getRow(4).getCell(1).getStringCellValue()).isEqualTo("A");
            assertThat(sheet.getRow(5).getCell(14).getStringCellValue()).isEqualTo("VOIDED");
            assertThat(sheet.getRow(5).getCell(15).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(DateUtil.isCellDateFormatted(sheet.getRow(4).getCell(0))).isTrue();
            assertThat(sheet.getRow(6).getCell(4).getNumericCellValue()).isEqualTo(30);
        }
    }

    @Test
    void ageingUsesReceivablesRowsAndWorkbookHasSameBucketsAndTotals() throws Exception {
        var json = service.ageing(CUSTOMER, 0, 20);
        assertThat(json.rows().items().getFirst().totalOwed()).isEqualByComparingTo(ageing.getFirst().totalOwed());
        assertThat(json.rows().items().getFirst().overdue31To60()).isEqualTo(ageing.getFirst().overdue31To60());
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(service.ageingExport(CUSTOMER).content()))) {
            var sheet = workbook.getSheetAt(0);
            assertThat(sheet.getLastRowNum() - 3).isEqualTo(json.rows().totalElements() + 1);
            assertThat(sheet.getRow(4).getCell(5).getNumericCellValue()).isEqualTo(10);
            assertThat(sheet.getRow(5).getCell(10).getNumericCellValue()).isEqualTo(100);
        }
    }

    @Test
    void ledgerWorkbookContainsSameMovementRowsOpeningClosingAndNumericBalances() throws Exception {
        var json = service.ledger(CUSTOMER, TODAY.minusDays(1), TODAY, 0, 20);
        var balance = json.balances().getFirst();
        assertThat(balance.opening()).isEqualByComparingTo("200");
        assertThat(balance.closing()).isEqualByComparingTo("200");
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(
                service.ledgerExport(CUSTOMER, TODAY.minusDays(1), TODAY).content()))) {
            var sheet = workbook.getSheetAt(0);
            assertThat(sheet.getLastRowNum() - 4).isEqualTo(json.rows().totalElements() + 2);
            assertThat(sheet.getRow(sheet.getLastRowNum()).getCell(11).getNumericCellValue()).isEqualTo(200);
        }
    }

    @Test
    void invalidDatesStatusAndPagesAreRejected() {
        assertThatThrownBy(() -> service.home(TODAY, TODAY.minusDays(1))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.home(null, TODAY.plusDays(1))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.receipts(TODAY, TODAY, CUSTOMER, "unknown", 0, 20))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.ageing(CUSTOMER, -1, 20)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.ledger(null, TODAY, TODAY, 0, 20)).isInstanceOf(BusinessException.class);
    }

    private static BigDecimal money(long amount) { return BigDecimal.valueOf(amount); }
    private static DebtEvent charge(LocalDate day, long amount) {
        return new DebtEvent(day, "charge", ITEM, "VND", DebtKind.CHARGE, "HD", "HD", "SO", 1, "Signing",
                money(amount), true, null);
    }
    private static AccountingReadModel.Receipt receipt(String ref, String status, long amount) {
        return new AccountingReadModel.Receipt(DemoData.demoId("receipt-unit:" + ref), TODAY, ref, CUSTOMER,
                money(amount), "VND", "SEPAY", "57540", "BANK", List.of(new AccountingReadModel.PaidLine(ITEM,
                1, "Signing", "HD", "SO", money(amount))), RECORDER, status,
                status.equals("VOIDED") ? Instant.parse("2026-12-05T10:00:00Z") : null);
    }
}
