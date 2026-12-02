package com.stockflow.assistant.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.i18n.Messages;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.inventory.api.StockAdjustmentDirection;
import com.stockflow.inventory.api.StockAdjustmentQueries;
import com.stockflow.inventory.api.StockAdjustmentReason;
import com.stockflow.inventory.api.StockAdjustmentStatus;
import com.stockflow.inventory.api.StockAdjustmentSummary;
import com.stockflow.invoicing.api.EInvoiceListing;
import com.stockflow.order.api.ProductionOrderQueries;
import com.stockflow.order.api.SalesQueues;
import com.stockflow.payment.api.PaymentQueues;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A work-queue row is read by people: its line carries the reader's words for a status or a reason, from the bundle,
 * and days as the screens write them - never a code such as {@code COUNT_VARIANCE} or {@code PRODUCER_OVERDUE}. The
 * documents' own codes (order, production order, e-invoice numbers) stay as they are.
 */
class WorkQueueReadsLabelsTest {

    private static final Instant NOW = Instant.parse("2026-12-02T01:00:00Z");
    private static final CurrentUser ADMIN = new CurrentUser(UUID.randomUUID(), "admin", Set.of(Role.SYSTEM_ADMIN),
            Set.of(), DataScope.ALL, Set.of());
    private static final WorkQueueReads.Narrowing NARROWING = new WorkQueueReads.Narrowing(ADMIN,
            LocalDate.of(2026, 12, 2), NOW, null, null);

    private final SalesQueues sales = mock(SalesQueues.class);
    private final ProductionOrderQueries productionOrders = mock(ProductionOrderQueries.class);
    private final StockAdjustmentQueries adjustments = mock(StockAdjustmentQueries.class);
    private final PaymentQueues payments = mock(PaymentQueues.class);
    private final EInvoiceListing invoices = mock(EInvoiceListing.class);
    private final CustomerService customers = mock(CustomerService.class);
    private final WorkQueueReads reads = new WorkQueueReads(null, sales, productionOrders, null, adjustments, payments,
            invoices, customers, bundles());

    @BeforeEach
    void vietnamese() {
        LocaleContextHolder.setLocale(Locale.forLanguageTag("vi"));
        when(customers.labels(any())).thenReturn(Map.of());
    }

    @AfterEach
    void reset() {
        LocaleContextHolder.resetLocaleContext();
    }

    @Test
    @DisplayName("pending adjustments: the reason and the direction in Vietnamese, the SKU and bin as they are")
    void adjustmentReasonAndDirection() {
        when(adjustments.adjustments(eq(StockAdjustmentStatus.PENDING_APPROVAL), isNull(), isNull(), isNull(),
                eq(0), anyInt(), anyString())).thenReturn(PageResponse.of(List.of(new StockAdjustmentSummary(
                UUID.randomUUID(), "ADJ-20261127-7002", "BDG-C18-2-B", "TUIL-NUD", null,
                StockAdjustmentDirection.WRITE_OFF, StockAdjustmentReason.COUNT_VARIANCE, null,
                StockAdjustmentStatus.PENDING_APPROVAL, UUID.randomUUID(), NOW, null, null, null, null, null, 0L,
                null, null, null)), 0, 5, 1));

        WorkQueueReads.Item item = reads.pendingAdjustments(NARROWING).items().getFirst();

        assertThat(item.label()).isEqualTo("ADJ-20261127-7002");
        assertThat(item.detail()).isEqualTo("TUIL-NUD · BDG-C18-2-B · Chênh lệch kiểm kê · Ghi giảm cả thùng");
    }

    @Test
    @DisplayName("late production orders: why in Vietnamese and the days late as words, not PRODUCER_OVERDUE · +10d")
    void productionFollowUpReason() {
        ProductionOrderQueries.ProductionOrderRow row = new ProductionOrderQueries.ProductionOrderRow(
                UUID.randomUUID(), "PRD-20261105-7087", "IN_PRODUCTION", UUID.randomUUID(), "SO-20261105-000001", 1,
                "Xưởng in mẫu", 7, "BDG", LocalDate.of(2026, 11, 20), LocalDate.of(2026, 11, 22), NOW, NOW, false, 0,
                null, List.of());
        when(productionOrders.followUps(any(), isNull(), isNull(), anyInt())).thenReturn(PageResponse.of(List.of(
                new ProductionOrderQueries.FollowUp(row, null, null, null,
                        ProductionOrderQueries.FollowUpReason.PRODUCER_OVERDUE, 10)), 0, 5, 1));

        WorkQueueReads.Item item = reads.productionOrdersLate(NARROWING).items().getFirst();

        assertThat(item.label()).isEqualTo("PRD-20261105-7087");
        assertThat(item.detail()).isEqualTo("Quá ngày nhà sản xuất hẹn · trễ 10 ngày")
                .as("the producer's name only for production-dispatch:READ").doesNotContain("Xưởng");
    }

    @Test
    @DisplayName("e-invoices to issue: the status and the missed deadline in Vietnamese, the order number as it is")
    void einvoiceStatus() {
        when(invoices.einvoices(any(), eq(NOW), anyInt())).thenReturn(PageResponse.of(List.of(
                new EInvoiceListing.EInvoiceRow("EINV-20261124-7001", "ORIGINAL", "DRAFT", false,
                        "SO-20261024-700129", null, null, null, null, null, NOW, true, null, null, null, "VND", null,
                        null, null, null, null)), 0, 5, 1));

        assertThat(reads.einvoicesToIssue(NARROWING).items().getFirst().detail())
                .isEqualTo("Nháp · SO-20261024-700129 · Quá hạn phát hành");
    }

    @Test
    @DisplayName("batches due today: the window as dd/MM/yyyy and the order's status in Vietnamese")
    void batchWindowAndStatus() {
        when(sales.batchesDue(any(), any(), anyInt())).thenReturn(PageResponse.of(List.of(new SalesQueues.BatchDue(
                UUID.randomUUID(), "SO-20261030-700096", null, "READY_TO_FULFILL", UUID.randomUUID(), 1,
                LocalDate.of(2026, 11, 29), LocalDate.of(2026, 12, 2), null)), 0, 5, 1));

        WorkQueueReads.Item item = reads.batchesDueToday(NARROWING).items().getFirst();

        assertThat(item.label()).isEqualTo("SO-20261030-700096 #1");
        assertThat(item.detail()).isEqualTo("29/11/2026 - 02/12/2026 · Sẵn sàng xuất kho");
    }

    @Test
    @DisplayName("transfers to review: why in Vietnamese; a reason the bundle does not know reads as itself")
    void bankReviewReason() {
        when(payments.transfersToReview(WorkQueueReads.ITEMS)).thenReturn(PageResponse.of(List.of(
                new PaymentQueues.TransferToReview(UUID.randomUUID(), new BigDecimal("50000000"), NOW, NOW,
                        "OVERPAYMENT"),
                new PaymentQueues.TransferToReview(UUID.randomUUID(), new BigDecimal("1000"), NOW, NOW,
                        "SOMETHING_NEW")), 0, 5, 2));

        assertThat(reads.bankTransactionsToReview(NARROWING).items()).extracting(WorkQueueReads.Item::detail)
                .containsExactly("Số tiền lớn hơn số còn phải thu của đợt", "SOMETHING_NEW");
    }

    private static Messages bundles() {
        ReloadableResourceBundleMessageSource source = new ReloadableResourceBundleMessageSource();
        source.setBasenames("classpath:i18n/messages");
        source.setDefaultEncoding(StandardCharsets.UTF_8.name());
        source.setFallbackToSystemLocale(false);
        return new Messages(source);
    }
}
