package com.stockflow.assistant.internal.service;

import com.stockflow.common.error.NotFoundException;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CreditTerms;
import com.stockflow.customer.api.CustomerLabel;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.api.CustomerSalesHistory;
import com.stockflow.order.api.QuoteCards;
import com.stockflow.order.api.QuotePriceBands;
import com.stockflow.payment.api.CreditPosition;
import com.stockflow.payment.api.PaymentService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The quote price review (contract §1.4) since B2.4: each line against the floor and the suggested price its SKU's cost
 * gives at the proposed cartons, and the last price sold - never a customer's own price, a standard price or a cost;
 * the credit only for a manager who may read it.
 */
class QuotePriceReviewTest {

    private static final UUID CUSTOMER = UUID.randomUUID();
    private static final UUID QUOTE = UUID.randomUUID();

    private final QuoteCards quotes = mock(QuoteCards.class);
    private final CustomerService customers = mock(CustomerService.class);
    private final QuotePriceBands bands = mock(QuotePriceBands.class);
    private final CustomerSalesHistory history = mock(CustomerSalesHistory.class);
    private final PaymentService payments = mock(PaymentService.class);
    private final QuotePriceReview review = new QuotePriceReview(quotes, customers, bands, history, payments);

    @Test
    @DisplayName("the suggested price is the reference, read at the line's proposed cartons; a price below the floor, "
            + "the suggested price and the last sale is flagged, with the delta negative")
    void suggestedPriceFirst() {
        quote(line(1, "CUP-A", 12, 50, "2700"));
        when(bands.bandsOf(any(), any())).thenReturn(Map.of(new QuotePriceBands.Asked("CUP-A", 12),
                new QuotePriceBands.Band(new BigDecimal("2800"), new BigDecimal("3000"), LocalDate.parse("2027-01-31"))));
        when(history.lastSold(any(), any())).thenReturn(Map.of("CUP-A", new CustomerSalesHistory.LastSold("CUP-A",
                new BigDecimal("2900"), "VND", LocalDate.parse("2026-10-01"), "SO-20261001-000007",
                UUID.randomUUID(), 10, 40)));

        QuotePriceReview.Review found = review.of(QUOTE, manager());

        verify(bands).bandsOf(eq(QUOTE), eq(List.of(new QuotePriceBands.Asked("CUP-A", 12))));
        QuotePriceReview.Line line = found.lines().getFirst();
        assertThat(line.floorUnitPrice()).isEqualByComparingTo("2800");
        assertThat(line.suggestedUnitPrice()).isEqualByComparingTo("3000");
        assertThat(line.costValidUntil()).isEqualTo(LocalDate.parse("2027-01-31"));
        assertThat(line.lastSoldUnitPrice()).isEqualByComparingTo("2900");
        assertThat(line.reference()).isEqualTo("SUGGESTED_PRICE");
        assertThat(line.deltaVsReference()).isEqualByComparingTo("-10.00");
        assertThat(line.flags()).containsExactly(QuotePriceReview.BELOW_FLOOR, QuotePriceReview.BELOW_REFERENCE,
                QuotePriceReview.BELOW_LAST_SOLD, QuotePriceReview.LAST_SOLD_OTHER_PACK);
        assertThat(found.flags()).contains("LINES_BELOW_FLOOR", "LINES_BELOW_REFERENCE", "LINES_BELOW_LAST_SOLD");
        assertThat(found.customerName()).isEqualTo("Công ty Ly Giấy");
    }

    @Test
    @DisplayName("without a cost covering the cartons there is no floor (NO_COST) and the last sale is the reference; "
            + "without either, the line has no reference")
    void referenceFallsBack() {
        quote(line(1, "CUP-A", 5, 50, "3400"), line(2, "CUP-B", 5, 50, "3100"), line(3, "CUP-C", 5, 50, "3000"));
        when(bands.bandsOf(any(), any())).thenReturn(Map.of(new QuotePriceBands.Asked("CUP-A", 5),
                new QuotePriceBands.Band(new BigDecimal("2900"), new BigDecimal("3200"), LocalDate.parse("2027-01-31"))));
        when(history.lastSold(any(), any())).thenReturn(Map.of("CUP-B", new CustomerSalesHistory.LastSold("CUP-B",
                new BigDecimal("3000"), "VND", LocalDate.parse("2026-10-01"), "SO-20261001-000007",
                UUID.randomUUID(), 5, 50)));

        QuotePriceReview.Review found = review.of(QUOTE, manager());
        List<QuotePriceReview.Line> lines = found.lines();

        assertThat(lines.get(0).reference()).isEqualTo("SUGGESTED_PRICE");
        assertThat(lines.get(0).deltaVsReference()).isEqualByComparingTo("6.25");
        assertThat(lines.get(0).flags()).isEmpty();
        assertThat(lines.get(1).reference()).isEqualTo("LAST_SOLD");
        assertThat(lines.get(1).deltaVsReference()).isEqualByComparingTo("3.33");
        assertThat(lines.get(1).floorUnitPrice()).isNull();
        assertThat(lines.get(1).flags()).containsExactly(QuotePriceReview.NO_COST);
        assertThat(lines.get(2).reference()).isNull();
        assertThat(lines.get(2).deltaVsReference()).isNull();
        assertThat(lines.get(2).flags()).containsExactly(QuotePriceReview.NO_COST, QuotePriceReview.NO_REFERENCE);
        assertThat(found.flags()).contains("LINES_WITHOUT_COST", "LINES_WITHOUT_REFERENCE")
                .doesNotContain("LINES_BELOW_FLOOR");
    }

    @Test
    @DisplayName("never a cost: no component of the panel's line names one")
    void noCost() {
        assertThat(Arrays.stream(QuotePriceReview.Line.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName))
                .doesNotContain("customerPrice", "standardPrice", "unitCost", "cost");
        assertThat(Arrays.stream(QuotePriceBands.Band.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName))
                .containsExactly("floorUnitPrice", "suggestedUnitPrice", "costValidUntil");
    }

    @Test
    @DisplayName("D1: a draft - also one waiting for the price review - is read against today's band, never the "
            + "frozen one")
    void aDraftReadsToday() {
        quote(line(1, "CUP-A", 12, 50, "2900"));
        when(bands.bandsOf(any(), any())).thenReturn(Map.of(new QuotePriceBands.Asked("CUP-A", 12),
                new QuotePriceBands.Band(new BigDecimal("2800"), new BigDecimal("3000"), LocalDate.parse("2027-01-31"))));
        when(history.lastSold(any(), any())).thenReturn(Map.of());

        QuotePriceReview.Review found = review.of(QUOTE, manager());

        assertThat(found.bandAsOf()).isEqualTo(QuotePriceReview.TODAY);
        assertThat(found.lines().getFirst().floorUnitPrice()).isEqualByComparingTo("2800");
        verify(bands, never()).sentBandsOf(any());
    }

    @Test
    @DisplayName("D1: a quote that left the draft is read against the band frozen at sending, by line; a band that "
            + "moved since (today's floor above the price, or no cost any more) changes nothing")
    void aSentQuoteReadsTheBandItWasSentWith() {
        QuoteCards.Line first = line(1, "CUP-A", 12, 50, "2900");
        QuoteCards.Line kept = line(2, "CUP-B", 5, 50, "3100");
        for (String status : List.of("SENT", "CHANGES_REQUESTED", "ACCEPTED", "CONVERTED", "EXPIRED")) {
            org.mockito.Mockito.reset(bands);
            quoteIn(status, first, kept);
            // Today the cost rose: the floor is above the price sent and CUP-B has no cost at all.
            when(bands.bandsOf(any(), any())).thenReturn(Map.of(new QuotePriceBands.Asked("CUP-A", 12),
                    new QuotePriceBands.Band(new BigDecimal("3500"), new BigDecimal("3800"),
                            LocalDate.parse("2027-03-31"))));
            when(bands.sentBandsOf(QUOTE)).thenReturn(Map.of(first.id(), new QuotePriceBands.Band(
                    new BigDecimal("2800"), new BigDecimal("3000"), LocalDate.parse("2027-01-31")),
                    kept.id(), new QuotePriceBands.Band(new BigDecimal("3000"), new BigDecimal("3100"),
                            LocalDate.parse("2027-01-31"))));
            when(history.lastSold(any(), any())).thenReturn(Map.of());

            QuotePriceReview.Review found = review.of(QUOTE, manager());

            assertThat(found.bandAsOf()).as(status).isEqualTo(QuotePriceReview.AS_SENT);
            assertThat(found.lines().get(0).floorUnitPrice()).as(status).isEqualByComparingTo("2800");
            assertThat(found.lines().get(0).suggestedUnitPrice()).isEqualByComparingTo("3000");
            assertThat(found.lines().get(0).costValidUntil()).isEqualTo(LocalDate.parse("2027-01-31"));
            assertThat(found.lines().get(0).flags()).as(status).doesNotContain(QuotePriceReview.BELOW_FLOOR,
                    QuotePriceReview.NO_COST);
            assertThat(found.lines().get(1).flags()).as(status).isEmpty();
            assertThat(found.flags()).as(status).doesNotContain("LINES_BELOW_FLOOR", "LINES_WITHOUT_COST");
            verify(bands, never()).bandsOf(any(), any());
        }
    }

    @Test
    @DisplayName("D1: a sent quote below the floor it was sent with stays flagged after the floor fell; a line with "
            + "no band frozen (sent before B2.3) has none")
    void aSentQuoteKeepsItsBelowFloor() {
        QuoteCards.Line below = line(1, "CUP-A", 12, 50, "800");
        QuoteCards.Line old = line(2, "CUP-B", 5, 50, "900");
        quoteIn("SENT", below, old);
        when(bands.bandsOf(any(), any())).thenReturn(Map.of(new QuotePriceBands.Asked("CUP-A", 12),
                new QuotePriceBands.Band(new BigDecimal("790"), new BigDecimal("850"), LocalDate.parse("2027-03-31"))));
        when(bands.sentBandsOf(QUOTE)).thenReturn(Map.of(below.id(), new QuotePriceBands.Band(new BigDecimal("825"),
                new BigDecimal("900"), LocalDate.parse("2027-01-31"))));
        when(history.lastSold(any(), any())).thenReturn(Map.of());

        QuotePriceReview.Review found = review.of(QUOTE, manager());

        assertThat(found.lines().get(0).floorUnitPrice()).isEqualByComparingTo("825");
        assertThat(found.lines().get(0).flags()).contains(QuotePriceReview.BELOW_FLOOR);
        assertThat(found.lines().get(1).floorUnitPrice()).isNull();
        assertThat(found.lines().get(1).flags()).contains(QuotePriceReview.NO_COST);
        assertThat(found.flags()).contains("LINES_BELOW_FLOOR", "LINES_WITHOUT_COST");
    }

    @Test
    @DisplayName("credit only for a caller who may read the customer's credit, computed as its screen does")
    void creditForWhoMaySeeIt() {
        quote(line(1, "CUP-A", 5, 50, null));
        when(bands.bandsOf(any(), any())).thenReturn(Map.of());
        when(history.lastSold(any(), any())).thenReturn(Map.of());

        QuotePriceReview.Review hidden = review.of(QUOTE, manager());
        assertThat(hidden.credit()).isNull();
        verify(payments, never()).creditPosition(any());
        assertThat(hidden.lines().getFirst().flags()).contains(QuotePriceReview.NOT_PRICED, QuotePriceReview.NO_COST,
                QuotePriceReview.NO_REFERENCE);

        when(customers.creditTerms(CUSTOMER)).thenReturn(new CreditTerms(CUSTOMER, true,
                new BigDecimal("100000000"), 30, "VND", null, null, null, 1));
        when(payments.creditPosition(CUSTOMER)).thenReturn(new CreditPosition(new BigDecimal("120000000"), true,
                new BigDecimal("5000000"), LocalDate.parse("2026-10-15")));

        QuotePriceReview.Review shown = review.of(QUOTE, manager("customer-credit-profiles:READ"));
        assertThat(shown.credit().limit()).isEqualByComparingTo("100000000");
        assertThat(shown.credit().outstanding()).isEqualByComparingTo("120000000");
        assertThat(shown.credit().available()).as("never below zero").isEqualByComparingTo("0");
        assertThat(shown.credit().overdue()).isEqualByComparingTo("5000000");
        assertThat(shown.flags()).contains("CREDIT_OVERDUE");
    }

    @Test
    @DisplayName("an unknown quote is 404")
    void unknownQuote() {
        when(quotes.quote(QUOTE)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> review.of(QUOTE, manager())).isInstanceOf(NotFoundException.class);
    }

    // ------------------------------------------------------------------------------------------------------------

    private void quote(QuoteCards.Line... lines) {
        quoteIn("DRAFT", lines);
    }

    private void quoteIn(String status, QuoteCards.Line... lines) {
        when(quotes.quote(QUOTE)).thenReturn(Optional.of(new QuoteCards.Card(QUOTE, "QT-20261127-0001", CUSTOMER,
                status, 1, Instant.now(), null, List.of(lines), null, null, null, null, null, null, 3)));
        when(customers.labels(any())).thenReturn(Map.of(CUSTOMER, new CustomerLabel(CUSTOMER, "Công ty Ly Giấy",
                "KH-001")));
    }

    private static QuoteCards.Line line(int no, String sku, int cartons, int perCarton, String price) {
        return new QuoteCards.Line(UUID.randomUUID(), no, sku, cartons, perCarton, cartons * perCarton,
                price == null ? null : new BigDecimal(price), null, null);
    }

    private static CurrentUser manager(String... more) {
        Set<PermissionCode> permissions = Arrays.stream(more).map(PermissionCode::parse).collect(Collectors.toSet());
        permissions.add(PermissionCode.parse("sales-quote-price-approvals:APPROVE"));
        return new CurrentUser(UUID.randomUUID(), "manager", Set.of(Role.SALES_MANAGER), permissions, DataScope.ALL,
                Set.of());
    }
}
