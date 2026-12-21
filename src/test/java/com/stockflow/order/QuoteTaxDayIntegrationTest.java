package com.stockflow.order;

import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveAddressCommand;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.PricingRequestService;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DrawnQuotes;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SendableQuotes;
import com.stockflow.support.VatOfTheDay;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Owner decision 21/12/2026 ({@code QuoteTaxDay}) against the real database: a quote reads its VAT rates on the delivery
 * day of the last batch its pricing request asks for - lines, carton surcharges and fees alike - and keeps them once
 * sent; the order copies them and the contract works from the order's total. The seeded reduction (8% STANDARD through
 * 31/12/2026) gives the case the decision was made for; a period of this test's own, far ahead (2098, removed after
 * each test, as {@code TaxRatePeriodIntegrationTest} does with 2099), pins the rule whatever day the suite runs on.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false", "stockflow.notification.email.provider=smtp",
        "stockflow.notification.email.customer.enabled=false"})
class QuoteTaxDayIntegrationTest {

    /** STANDARD at 7% over the first half of 2098: a rate no seed carries. */
    private static final LocalDate PERIOD_FROM = LocalDate.of(2098, 1, 1);
    private static final LocalDate PERIOD_TO = LocalDate.of(2098, 6, 30);
    private static final BigDecimal PERIOD_RATE = new BigDecimal("7.00");

    @Autowired DrawnQuotes drawnQuotes;
    @Autowired Quotes quotes;
    @Autowired SalesContracts contracts;
    @Autowired PricingRequestService requestService;
    @Autowired OrderService orders;
    @Autowired CustomerService customers;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;
    @MockitoBean JavaMailSenderImpl mail;

    private CurrentUser sales;
    private CurrentUser portal;
    private UUID customerId;

    @BeforeEach
    void setUp() {
        UUID salesUser = tx.execute(s -> ReferenceRows.user(entityManager));
        sales = new CurrentUser(salesUser, "sales-" + salesUser, Set.of(Role.SALES_STAFF), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        UUID portalUser = tx.execute(s -> ReferenceRows.user(entityManager));
        portal = new CurrentUser(portalUser, "portal-" + portalUser, Set.of(Role.CUSTOMER), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        customerId = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, phone, status, version, created_at)
                VALUES (?, ?, 'Cong ty Ngay Thue', ?, '0901234567', 'ACTIVE', 0, NOW())""",
                customerId, portalUser, "taxday-" + customerId + "@example.com"));
        customers.addAddress(customerId, salesUser, true, new SaveAddressCommand("SHIPPING", "Nguyen Van A",
                "0901234567", "1 Le Loi", null, "26734", "Ben Nghe", "79", "Ho Chi Minh", "VN", null, true, null));
        tx.executeWithoutResult(s -> jdbc.update("INSERT INTO ordering.tax_rate_period (id, tax_class, rate, "
                + "valid_from, valid_to, note) VALUES (?, 'STANDARD', ?, ?, ?, 'test')", Identifiers.newId(),
                PERIOD_RATE, java.sql.Date.valueOf(PERIOD_FROM), java.sql.Date.valueOf(PERIOD_TO)));
    }

    @AfterEach
    void removePeriods() {
        tx.executeWithoutResult(s -> jdbc.update("DELETE FROM ordering.tax_rate_period WHERE valid_from >= DATE "
                + "'2098-01-01' AND valid_from < DATE '2099-01-01'"));
    }

    /** {@code cartons} cartons of 10 at 3,000 VND a piece, in {@code batches} batches, 1,000 VND a carton surcharged. */
    private static Quotes.Draft draft(String sku, int cartons, int batches) {
        return new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null, List.of(new Quotes.Line(sku, cartons,
                List.of(new Quotes.Tier(1, new BigDecimal("3000"))), false, null, null, null, null,
                new BigDecimal("1000"), "Dong goi kep chong am")), null, List.of(), batches, null, null);
    }

    private String sku() {
        return CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 10, "STANDARD", false).sku();
    }

    /** Every rate on the quote: its lines', and each fee's - the plate fee and the carton surcharge among them. */
    private static void assertEveryRate(Quotes.QuoteView quote, BigDecimal rate) {
        assertThat(quote.lines()).allSatisfy(line -> assertThat(line.taxRate()).isEqualByComparingTo(rate));
        assertThat(quote.fees()).extracting(Quotes.FeeView::kind)
                .contains(FeeKind.PLATE_FEE, FeeKind.CARTON_SURCHARGE);
        assertThat(quote.fees()).allSatisfy(fee -> assertThat(fee.taxRate()).isEqualByComparingTo(rate));
    }

    @Test
    @DisplayName("Drawn in the 8% reduction for goods delivered in March 2027: 10% on lines, carton surcharge and plate "
            + "fee; the order copies it, the contract plan adds up to the order's total")
    void aQuoteForMarchTwentyTwentySevenTakesItsRate() {
        LocalDate march = LocalDate.of(2027, 3, 10);
        LocalDate delivery = march.isAfter(LocalDate.now(com.stockflow.common.domain.BusinessCalendar.ZONE)) ? march
                : LocalDate.now(com.stockflow.common.domain.BusinessCalendar.ZONE).plusMonths(3);
        BigDecimal rate = VatOfTheDay.of(jdbc, "STANDARD", delivery);
        String sku = sku();
        CustomerSkuRows.stock(jdbc, tx, sku, 100);

        Quotes.QuoteView drafted = drawnQuotes.create(sales, customerId, draft(sku, 3, 1), List.of(delivery));

        assertEveryRate(drafted, rate);
        // 90,000 of goods + 3,000 of surcharge + the plates' 400,000, each at the delivery day's rate.
        BigDecimal tax = VatOfTheDay.tax(90_000, rate).add(VatOfTheDay.tax(3_000, rate))
                .add(VatOfTheDay.tax(400_000, rate));
        assertThat(drafted.proposed().tax()).isEqualByComparingTo(tax);

        Quotes.QuoteView sent = new SendableQuotes(quotes).send(sales, drafted.id(), drafted.version());
        Quotes.QuoteView accepted = quotes.accept(portal, sent.id(), new Quotes.Acceptance(
                quotes.get(portal, sent.id()).version(), Map.of()));
        assertThat(accepted.status()).isEqualTo(QuoteStatus.ACCEPTED);
        UUID orderId = quotes.convert(sales, accepted.id(), new Quotes.Conversion(accepted.version(), null, null))
                .convertedOrder().orderId();

        // ck_order_line_tax and check_order_carton_surcharges held at the commit: the rows are there, at one rate.
        assertThat(jdbc.queryForList("SELECT DISTINCT tax_rate FROM ordering.order_line WHERE order_id = ?",
                BigDecimal.class, orderId)).singleElement().satisfies(r -> assertThat(r).isEqualByComparingTo(rate));
        assertThat(jdbc.queryForList("SELECT DISTINCT tax_rate FROM ordering.order_fee_line WHERE order_id = ?",
                BigDecimal.class, orderId)).singleElement().satisfies(r -> assertThat(r).isEqualByComparingTo(rate));
        OrderSummary order = orders.findById(orderId).orElseThrow();
        assertThat(order.charges().taxTotal().amount()).isEqualByComparingTo(tax);

        tx.executeWithoutResult(s -> jdbc.update("INSERT INTO customer.customer_legal_profile (id, customer_id, "
                + "registered_address, representative_name, representative_title, version, created_at) VALUES (?, ?, "
                + "'1 Le Loi', 'Tran Van A', 'Director', 0, NOW())", Identifiers.newId(), customerId));
        UUID line = jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ?", UUID.class, orderId);
        SalesContracts.ContractView contract = WithCurrentUser.call(sales, DataScope.ALL, () -> contracts.create(sales,
                orderId, new SalesContracts.Draft(null, List.of(new SalesContracts.Batch(delivery, delivery,
                        List.of(new SalesContracts.BatchLine(line, 3)))), null)));
        assertThat(contract.totals().totalAmount()).isEqualByComparingTo(order.total().amount());
        assertThat(contract.paymentPlan().stream().map(SalesContracts.InstallmentView::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo(order.total().amount());
    }

    @Test
    @DisplayName("Every batch inside a period: the period's rate")
    void everyBatchInsideAPeriod() {
        Quotes.QuoteView quote = drawnQuotes.create(sales, customerId, draft(sku(), 4, 2),
                List.of(LocalDate.of(2098, 3, 2), LocalDate.of(2098, 6, 1)));

        assertEveryRate(quote, PERIOD_RATE);
    }

    @Test
    @DisplayName("Batches either side of a rate change: the last batch's rate for the whole quote (accepted limitation)")
    void batchesEitherSideTakeTheLastBatchsRate() {
        LocalDate after = LocalDate.of(2098, 9, 15);
        Quotes.QuoteView quote = drawnQuotes.create(sales, customerId, draft(sku(), 4, 2),
                List.of(LocalDate.of(2098, 3, 2), after));

        assertEveryRate(quote, VatOfTheDay.of(jdbc, "STANDARD", after));
        assertThat(VatOfTheDay.of(jdbc, "STANDARD", after)).isNotEqualByComparingTo(PERIOD_RATE);
    }

    @Test
    @DisplayName("A request naming no delivery day: today's rates, as before")
    void noDeliveryDayTakesToday() {
        Quotes.QuoteView quote = drawnQuotes.create(sales, customerId, draft(sku(), 3, 1), List.of());

        assertEveryRate(quote, VatOfTheDay.standard(jdbc));
    }

    @Test
    @DisplayName("A DRAFT revised after its request's delivery day moved: the rates are read again on the new day")
    void aRevisedDraftReadsTheRatesAgain() {
        String sku = sku();
        Quotes.QuoteView drafted = drawnQuotes.create(sales, customerId, draft(sku, 3, 1),
                List.of(LocalDate.of(2098, 3, 2)));
        assertEveryRate(drafted, PERIOD_RATE);
        // Sales revise the request (the day the customer wants moved out of the period); the DRAFT is rebased on the
        // costed revision and reads its rates again on the revision's day. A request's own dates never change
        // (the database refuses it), so a revision is the one way the day moves.
        LocalDate moved = LocalDate.of(2098, 9, 15);
        UUID requestId = jdbc.queryForObject("SELECT pricing_request_id FROM ordering.quote WHERE id = ?", UUID.class,
                drafted.id());
        long version = jdbc.queryForObject("SELECT version FROM ordering.pricing_request WHERE id = ?", Long.class,
                requestId);
        UUID address = jdbc.queryForObject("SELECT id FROM customer.address WHERE customer_id = ? AND type = "
                + "'SHIPPING' ORDER BY is_default DESC, created_at, id LIMIT 1", UUID.class, customerId);
        WithCurrentUser.call(sales, DataScope.ALL, () -> requestService.revise(sales, requestId,
                new PricingRequestService.Revise(version, "Khach doi ngay giao", 1, moved, List.of(moved), address,
                        null, List.of(new PricingRequestService.LineInput(sku, null, 3, List.of(3), null)))));

        Quotes.QuoteView revised = drawnQuotes.rebased(sales, drafted.id(), Map.of());

        assertEveryRate(revised, VatOfTheDay.of(jdbc, "STANDARD", moved));
    }

    @Test
    @DisplayName("A SENT quote keeps its rates when a period covering its delivery day is added afterwards")
    void aSentQuoteKeepsItsRates() {
        LocalDate delivery = LocalDate.of(2098, 9, 15);
        BigDecimal before = VatOfTheDay.of(jdbc, "STANDARD", delivery);
        Quotes.QuoteView drafted = drawnQuotes.create(sales, customerId, draft(sku(), 3, 1), List.of(delivery));
        Quotes.QuoteView sent = new SendableQuotes(quotes).send(sales, drafted.id(), drafted.version());
        assertThat(sent.status()).isEqualTo(QuoteStatus.SENT);

        tx.executeWithoutResult(s -> jdbc.update("INSERT INTO ordering.tax_rate_period (id, tax_class, rate, "
                + "valid_from, valid_to, note) VALUES (?, 'STANDARD', 6.00, DATE '2098-09-01', DATE '2098-09-30', "
                + "'test')", Identifiers.newId()));

        assertEveryRate(quotes.get(sales, sent.id()), before);
        assertThat(jdbc.queryForList("SELECT DISTINCT tax_rate FROM ordering.quote_line WHERE quote_id = ?",
                BigDecimal.class, sent.id())).singleElement().satisfies(r -> assertThat(r).isEqualByComparingTo(before));
    }
}
