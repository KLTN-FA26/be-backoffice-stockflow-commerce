package com.stockflow.order;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SendableQuotes;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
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
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Owner decision 21/12/2026 (replacing C1 of 29/11) against the real database: the draft contract of an order whose
 * quote was drawn from a pricing request starts from the request's delivery batches - each line's cartons in each -
 * and carries the request's batch count, so the back office warns when Sales change the number; Sales still edit it
 * freely. An order from no pricing request is drawn up as before: one batch of every carton.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.provider=smtp", "stockflow.notification.email.customer.enabled=false"})
class ContractScheduleFromPricingRequestIntegrationTest {

    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");

    @Autowired com.stockflow.support.DrawnQuotes drawnQuotes;
    @Autowired Quotes quotes;
    @Autowired SalesContracts contracts;
    @Autowired OrderRepository orderRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;
    @MockitoBean JavaMailSenderImpl mail;

    private CurrentUser sales;
    private CurrentUser portal;
    private UUID customerId;
    private String cup;
    private String mug;

    @BeforeEach
    void setUp() {
        UUID salesUser = tx.execute(s -> ReferenceRows.user(entityManager));
        sales = new CurrentUser(salesUser, "sales-" + salesUser, Set.of(Role.SALES_STAFF), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        UUID portalUser = tx.execute(s -> ReferenceRows.user(entityManager));
        portal = new CurrentUser(portalUser, "portal-" + portalUser, Set.of(Role.CUSTOMER), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        UUID accountant = tx.execute(s -> ReferenceRows.user(entityManager));
        customerId = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO customer.customer (id, user_id, full_name, email, phone, status, version, created_at)
                    VALUES (?, ?, 'Cong ty YCG', ?, '0901234567', 'ACTIVE', 0, NOW())""",
                    customerId, portalUser, "ycg-" + customerId + "@example.com");
            jdbc.update("""
                    INSERT INTO customer.customer_legal_profile (id, customer_id, registered_address,
                        representative_name, representative_title, version, created_at)
                    VALUES (?, ?, '12 Nguyen Hue, TP HCM', 'Le Van D', 'Director', 0, NOW())""",
                    Identifiers.newId(), customerId);
            jdbc.update("""
                    INSERT INTO customer.credit_profile (id, customer_id, credit_limit, credit_term_days, approved_by,
                        approved_at)
                    VALUES (?, ?, 100000000, 30, ?, NOW())""", Identifiers.newId(), customerId, accountant);
        });
        cup = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 10, "STANDARD", false).sku();
        mug = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 10, "STANDARD", false).sku();
    }

    @Test
    @DisplayName("21/12: the draft starts from the request's batches and keeps its count; Sales change it, warned only")
    void prefilledFromTheRequest() {
        UUID orderId = converted(3, Map.of(cup, List.of(4, 3, 3), mug, List.of(6, 0, 0)));
        UUID cupLine = lineOf(orderId, cup);
        UUID mugLine = lineOf(orderId, mug);

        SalesContracts.ContractView drawn = asSales(() -> contracts.create(sales, orderId,
                new SalesContracts.Draft(null, null, null)));

        assertThat(drawn.deliverySchedule()).extracting(SalesContracts.BatchView::seq).containsExactly(1, 2, 3);
        assertThat(drawn.deliverySchedule()).extracting(batch -> cartons(batch, cupLine)).containsExactly(4, 3, 3);
        assertThat(drawn.deliverySchedule()).extracting(batch -> cartons(batch, mugLine)).containsExactly(6, 0, 0);
        assertThat(drawn.requestedBatchCount()).isEqualTo(3);
        assertThat(drawn.scheduleWarning()).as("the schedule is the request's: nothing to warn of").isNull();
        assertThat(asSales(() -> contracts.get(orderId)).requestedBatchCount()).isEqualTo(3);

        // Sales put everything in one batch: allowed, the count the request asked stays for the warning.
        LocalDate day = LocalDate.now(VIETNAM).plusDays(21);
        SalesContracts.ContractView edited = asSales(() -> contracts.edit(sales, orderId, drawn.version(),
                new SalesContracts.Draft(null, List.of(new SalesContracts.Batch(day, day, List.of(
                        new SalesContracts.BatchLine(cupLine, 10), new SalesContracts.BatchLine(mugLine, 6)))),
                        null)));
        assertThat(edited.deliverySchedule()).hasSize(1);
        assertThat(edited.requestedBatchCount()).isEqualTo(3);
        assertThat(edited.scheduleWarning()).isEqualTo(new SalesContracts.ScheduleWarning(3, 1));
    }

    @Test
    @DisplayName("21/12: an order from no pricing request is drawn up as before - one batch, no request count")
    void orderWithoutRequestUnchanged() {
        CustomerSkuRows.Issued sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 50, "STANDARD", true);
        UUID orderId = tx.execute(s -> {
            OrderLine line = Order.line(Identifiers.newId(), new Sku(sku.sku()), 1000, Money.vnd(2_000), null)
                    .withCartons(sku.uomConversionId(), 20, 50).withTax(BigDecimal.TEN);
            Order order = Order.draft(orderRepository.nextOrderNumber(LocalDate.now(VIETNAM)), customerId,
                    Identifiers.newId(), List.of(line), Instant.now());
            return orderRepository.save(order).id().value();
        });

        SalesContracts.ContractView drawn = asSales(() -> contracts.create(sales, orderId,
                new SalesContracts.Draft(null, null, null)));

        assertThat(drawn.deliverySchedule()).singleElement()
                .satisfies(batch -> assertThat(batch.lines()).singleElement()
                        .satisfies(line -> assertThat(line.cartons()).isEqualTo(20)));
        assertThat(drawn.requestedBatchCount()).isNull();
    }

    // ---- fixtures ---------------------------------------------------------------------------------------------------

    private <T> T asSales(Supplier<T> call) {
        return WithCurrentUser.call(sales, DataScope.ALL, call);
    }

    private static int cartons(SalesContracts.BatchView batch, UUID orderLineId) {
        return batch.lines().stream().filter(line -> line.orderLineId().equals(orderLineId))
                .mapToInt(SalesContracts.BatchLineView::cartons).sum();
    }

    private UUID lineOf(UUID orderId, String sku) {
        return jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ? AND sku = ?", UUID.class,
                orderId, sku);
    }

    /** A quote drawn from a request of {@code batches} batches split as {@code split} says, sent, accepted, converted. */
    private UUID converted(int batches, Map<String, List<Integer>> split) {
        List<Quotes.Line> lines = new java.util.ArrayList<>();
        new java.util.TreeMap<>(split).forEach((sku, perBatch) -> lines.add(new Quotes.Line(sku,
                perBatch.stream().mapToInt(Integer::intValue).sum(), List.of(new Quotes.Tier(1,
                new BigDecimal("3000"))), false, perBatch, null)));
        Quotes.Draft draft = new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null, lines, null, List.of(),
                batches, null, null);
        Quotes.QuoteView drafted = drawnQuotes.create(sales, customerId, draft);
        Quotes.QuoteView sent = new SendableQuotes(quotes).send(sales, drafted.id(), drafted.version());
        Quotes.QuoteView seen = quotes.get(portal, sent.id());
        Map<UUID, Integer> as = new LinkedHashMap<>();
        seen.lines().forEach(line -> as.put(line.id(), line.cartons()));
        Quotes.QuoteView accepted = quotes.accept(portal, sent.id(), new Quotes.Acceptance(seen.version(), as));
        return quotes.convert(sales, accepted.id(), new Quotes.Conversion(accepted.version(), null, null))
                .convertedOrder().orderId();
    }
}
