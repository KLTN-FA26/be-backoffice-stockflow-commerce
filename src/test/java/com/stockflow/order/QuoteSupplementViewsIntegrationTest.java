package com.stockflow.order;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.common.storage.FileUpload;
import com.stockflow.common.storage.IncomingFiles;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.QuoteSupplementService;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.payment.api.PaymentService;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SendableQuotes;
import com.stockflow.support.TestPdfs;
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
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What the views say of supplementary quotes (flow audit 2026-12-03 §6.3-§6.5; the back office's and the portal's
 * requests 4-7 and 9-11 of 2026-12-03): the contract, the order, the quote list and the revision history name the
 * supplement, the customer only once it was sent to them; and a KEEP line keeps the order line's own carton and VAT
 * rate. The scenarios of the supplement itself are {@link QuoteSupplementIntegrationTest}'s; the fixtures are its.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@RecordApplicationEvents
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.provider=smtp", "stockflow.notification.email.customer.enabled=false"})
class QuoteSupplementViewsIntegrationTest {

    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");
    @Autowired
    com.stockflow.support.DrawnQuotes drawnQuotes;


    @Autowired Quotes quotes;
    @Autowired QuoteSupplementService supplements;
    @Autowired CustomerService customers;
    @Autowired SalesContracts contracts;
    @Autowired OrderService orders;
    @Autowired PaymentService payments;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;
    @Autowired ApplicationEvents events;
    @Autowired com.stockflow.order.internal.service.OrderSupplementViews orderViews;
    @Autowired com.stockflow.order.api.QuoteCards quoteCards;
    @Autowired com.stockflow.order.api.ContractCards contractCards;
    @MockitoBean JavaMailSenderImpl mail;

    private CurrentUser sales;
    private CurrentUser portal;
    private UUID customerId;
    private String cup;
    private String mug;
    private String bowl;
    private LocalDate today;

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
                    VALUES (?, ?, 'Cong ty BS', ?, '0901234567', 'ACTIVE', 0, NOW())""",
                    customerId, portalUser, "bs-" + customerId + "@example.com");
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
        bowl = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 10, "STANDARD", false).sku();
        today = LocalDate.now(VIETNAM);
    }

    // ---- scenarios --------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("Requests 4-7, 9-10: an open supplement is named on the contract (signing off), on the order and on "
            + "the quote list; the customer sees it only once sent; accepted, the order lists it, the revision it "
            + "ended names it, and the customer's reopened contract says which supplement it is redone for")
    void theViewsNameTheSupplement() {
        Quotes.QuoteView base = converted(Map.of(cup, 4));
        UUID orderId = base.convertedOrder().orderId();
        String orderNumber = base.convertedOrder().orderNumber();
        SalesContracts.ContractView sent = asSales(() -> contracts.send(sales, orderId,
                drawn(orderId, oneBatch(orderId)).version()));
        assertThat(asSales(() -> contracts.customerContract(customerId, orderId)).canSign()).isTrue();

        Quotes.QuoteView opened = open(base.id(), List.of(change(cup, 6, lineOf(orderId, cup))));
        // 4: the supplement says what it amends.
        assertThat(opened.supplement().amendsOrderNumber()).isEqualTo(orderNumber);
        assertThat(opened.supplement().baseQuoteNumber()).isEqualTo(base.quoteNumber());
        // 5: the list tells a supplement from a standard quote.
        List<Quotes.Row> rows = quotes.list(sales, new Quotes.Criteria(customerId, null, base.quoteNumber(), 0, 20,
                null)).items();
        assertThat(rows).extracting(Quotes.Row::id, Quotes.Row::kind, Quotes.Row::baseQuoteId)
                .contains(org.assertj.core.groups.Tuple.tuple(opened.id(), "SUPPLEMENT", base.id()),
                        org.assertj.core.groups.Tuple.tuple(base.id(), "STANDARD", null));
        // 6 / 11: the contract names it and is not signable while it is open.
        SalesContracts.ContractView staff = asSales(() -> contracts.get(orderId));
        assertThat(staff.openSupplement()).isNotNull();
        assertThat(staff.openSupplement().quoteId()).isEqualTo(opened.id());
        assertThat(staff.openSupplement().quoteNumber()).isEqualTo(opened.quoteNumber());
        assertThat(staff.openSupplement().visibleToCustomer()).isFalse();
        assertThat(staff.canSign()).isFalse();
        SalesContracts.ContractView portalBefore = asSales(() -> contracts.customerContract(customerId, orderId));
        assertThat(portalBefore.canSign()).isFalse();
        assertThat(portalBefore.openSupplement()).as("a supplement Sales still write is not named").isNull();
        // 9 / 11: the order too.
        assertThat(orderViews.open(orderId, false).quoteId()).isEqualTo(opened.id());
        assertThat(orderViews.open(orderId, true)).isNull();

        Quotes.QuoteView sentSupplement = sentAsIs(priced(opened, List.of()));
        assertThat(asSales(() -> contracts.customerContract(customerId, orderId)).openSupplement().quoteNumber())
                .as("sent: the customer reads why the contract waits").isEqualTo(opened.quoteNumber());
        assertThat(orderViews.open(orderId, true).visibleToCustomer()).isTrue();
        assertThat(quotes.get(portal, sentSupplement.id()).supplement().amendsOrderNumber())
                .as("17 §5.2: the order is PENDING_CONTRACT, the customer's").isEqualTo(orderNumber);

        acceptedAsSent(sentSupplement);

        // 9: the order lists what amended it.
        assertThat(orderViews.amendments(orderId)).singleElement().satisfies(a -> {
            assertThat(a.supplementQuoteId()).isEqualTo(opened.id());
            assertThat(a.supplementNumber()).isEqualTo(opened.quoteNumber());
            assertThat(a.contractRevision()).isEqualTo(2);
            assertThat(a.totalAfter()).isGreaterThan(a.totalBefore());
        });
        assertThat(orderViews.open(orderId, false)).isNull();
        // 10: the revision the supplement ended says so.
        assertThat(asSales(() -> contracts.revisions(orderId))).filteredOn(r -> r.revision() == 1).singleElement()
                .satisfies(r -> {
                    assertThat(r.changeCause()).isEqualTo("SUPPLEMENT");
                    assertThat(r.supplementNumber()).isEqualTo(opened.quoteNumber());
                });
        // 7: the reopened contract is redone for the supplement - the staff's and the customer's view say which.
        SalesContracts.ContractView redone = asSales(() -> contracts.get(orderId));
        assertThat(redone.revisingFor()).isNotNull();
        assertThat(redone.revisingFor().supplementNumber()).isEqualTo(opened.quoteNumber());
        assertThat(redone.revisingFor().revision()).isEqualTo(2);
        assertThat(redone.openSupplement()).isNull();
        SalesContracts.ContractView portalAfter = asSales(() -> contracts.customerContract(customerId, orderId));
        assertThat(portalAfter.status()).isEqualTo("CHANGES_REQUESTED");
        assertThat(portalAfter.revisingFor().supplementQuoteId()).isEqualTo(opened.id());
        assertThat(sent.revision()).isEqualTo(1);
        // Design §7.6: the chat cards - the supplement's QUOTE card says what it is and of which quote; the contract's
        // card, which supplement redid it.
        assertThat(quoteCards.quote(opened.id()).orElseThrow()).satisfies(card -> {
            assertThat(card.kind()).isEqualTo("SUPPLEMENT");
            assertThat(card.baseNumber()).isEqualTo(base.quoteNumber());
        });
        assertThat(quoteCards.quote(base.id()).orElseThrow()).satisfies(card -> {
            assertThat(card.kind()).isEqualTo("STANDARD");
            assertThat(card.baseNumber()).isNull();
        });
        assertThat(contractCards.contract(orderId, redone.id()).orElseThrow().amendedBy())
                .isEqualTo(opened.quoteNumber());
    }

    @Test
    @DisplayName("Request 4: while the order is a DRAFT the customer's supplement view does not name it (17 §5.2)")
    void aDraftOrderIsNotNamedToTheCustomer() {
        Quotes.QuoteView base = converted(Map.of(cup, 4));
        UUID orderId = base.convertedOrder().orderId();
        Quotes.QuoteView opened = open(base.id(), List.of(change(cup, 5, lineOf(orderId, cup))));
        Quotes.QuoteView sentSupplement = sentAsIs(priced(opened, List.of()));
        Quotes.QuoteView seen = quotes.get(portal, sentSupplement.id());
        assertThat(seen.supplement().amendsOrderNumber()).isNull();
        assertThat(seen.supplement().baseQuoteNumber()).isEqualTo(base.quoteNumber());
        assertThat(quotes.get(sales, sentSupplement.id()).supplement().amendsOrderNumber())
                .isEqualTo(base.convertedOrder().orderNumber());
    }

    @Test
    @DisplayName("Request 11: a several-batch contract left stale says since when and what no longer matches")
    void aStaleContractSaysWhy() {
        Quotes.QuoteView base = converted(Map.of(cup, 4));
        UUID orderId = base.convertedOrder().orderId();
        UUID cupLine = lineOf(orderId, cup);
        drawn(orderId, List.of(
                new SalesContracts.Batch(today.plusDays(21), today.plusDays(23),
                        List.of(new SalesContracts.BatchLine(cupLine, 2))),
                new SalesContracts.Batch(today.plusDays(35), today.plusDays(37),
                        List.of(new SalesContracts.BatchLine(cupLine, 2)))));
        assertThat(asSales(() -> contracts.get(orderId)).contentStaleSince()).isNull();
        Quotes.QuoteView opened = open(base.id(), List.of(new com.stockflow.support.PricingRequests.Line(bowl, 3,
                null, null)));
        acceptedAsSent(priced(opened, List.of(new Quotes.Fee(FeeKind.PLATE_FEE, bowl, new BigDecimal("400000")))));

        SalesContracts.ContractView stale = asSales(() -> contracts.get(orderId));
        assertThat(stale.contentStaleSince()).isNotNull();
        assertThat(stale.contentMismatches()).contains("UNSCHEDULED_LINES");
        assertThatThrownBy(() -> asSales(() -> contracts.customerContract(customerId, orderId)))
                .as("a first draft is Sales' work: the customer reads no contract, stale or not")
                .extracting(QuoteSupplementViewsIntegrationTest::code).isEqualTo(ErrorCode.SALES_CONTRACT_NOT_FOUND);
    }

    @Test
    @DisplayName("§6.3 + demo seed: both demo orders open a supplement (from a SUPPLEMENT request adding another SKU of "
            + "the customer, D16); its KEEP lines carry the order line's own carton (SO-20261120-900001 was taken in a "
            + "carton since retired) and VAT rate, not today's")
    void demoOrdersOpenASupplementKeepingTheirCarton() {
        for (String number : List.of("SO-20261120-900001", "SO-20261202-900002")) {
            Map<String, Object> ordered = jdbc.queryForMap("""
                    SELECT l.id, l.uom_conversion_id, l.units_per_carton, l.tax_rate, q.id AS quote_id
                      FROM ordering.customer_order o JOIN ordering.order_line l ON l.order_id = o.id
                      JOIN ordering.quote q ON q.converted_order_id = o.id AND q.kind = 'STANDARD'
                     WHERE o.order_number = ?""", number);
            // The demo customers are looked after by their own salesperson (BR-16): that person opens it.
            UUID owner = jdbc.queryForObject("SELECT c.sales_owner_id FROM customer.customer c JOIN "
                    + "ordering.customer_order o ON o.customer_id = c.id WHERE o.order_number = ?", UUID.class, number);
            CurrentUser theirs = new CurrentUser(owner, "owner-" + owner, Set.of(Role.SALES_STAFF), Set.of(),
                    DataScope.ALL, Set.of(), Set.of());
            // Another SKU of the customer to add (a request has at least one line); one is issued when the demo
            // customer has none besides what the order holds.
            UUID customerOfOrder = jdbc.queryForObject("SELECT customer_id FROM ordering.customer_order "
                    + "WHERE order_number = ?", UUID.class, number);
            String other = jdbc.queryForList("""
                    SELECT c.sku FROM product.customer_skus c
                      JOIN ordering.customer_order o ON o.customer_id = c.customer_id
                     WHERE o.order_number = ? AND c.design_snapshot_id IS NOT NULL AND c.status = 'ACTIVE'
                       AND c.sku NOT IN (SELECT l.sku FROM ordering.order_line l WHERE l.order_id = o.id)
                       AND EXISTS (SELECT 1 FROM inventory.uom_conversions u WHERE u.variant_id = c.variant_id AND u.active)
                     ORDER BY c.sku LIMIT 1""", String.class, number).stream().findFirst()
                    .orElseGet(() -> com.stockflow.support.CustomerSkuRows.issueApproved(jdbc, tx, entityManager,
                            customerOfOrder, 10).sku());
            // A supplement's SKUs are of designs in the quote's project (tg_quote_line_in_project): the added SKU's
            // design is put there when the quote has one.
            tx.executeWithoutResult(s -> jdbc.update("""
                    UPDATE design.design_draft d SET project_id = q.project_id
                      FROM ordering.quote q, product.customer_skus c, design.design_snapshot n
                     WHERE q.id = ? AND q.project_id IS NOT NULL AND c.sku = ? AND n.id = c.design_snapshot_id
                       AND d.id = n.draft_id AND d.project_id IS DISTINCT FROM q.project_id""",
                    ordered.get("quote_id"), other));
            UUID request = drawnQuotes.costedSupplement(theirs, (UUID) ordered.get("quote_id"),
                    List.of(new com.stockflow.support.PricingRequests.Line(other, 2, null, null)), Map.of()).id();
            tx.executeWithoutResult(s -> {
                Quotes.QuoteView opened = supplements.open(theirs, (UUID) ordered.get("quote_id"), UUID.randomUUID(),
                        null, request);
                assertThat(opened.supplement().amendsOrderNumber()).isEqualTo(number);
                entityManager.flush();
                Map<String, Object> kept = jdbc.queryForMap("SELECT line_role, uom_conversion_id, units_per_carton, "
                        + "tax_rate FROM ordering.quote_line WHERE quote_id = ? AND amends_order_line_id = ?",
                        opened.id(), ordered.get("id"));
                assertThat(kept.get("line_role")).isEqualTo("KEEP");
                assertThat(kept.get("uom_conversion_id")).as(number).isEqualTo(ordered.get("uom_conversion_id"));
                assertThat(kept.get("units_per_carton")).as(number).isEqualTo(ordered.get("units_per_carton"));
                assertThat((BigDecimal) kept.get("tax_rate")).as(number)
                        .isEqualByComparingTo((BigDecimal) ordered.get("tax_rate"));
                s.setRollbackOnly();   // the demo orders stay as the seed left them, for the other tests
            });
        }
    }

    /** Sent as it is. */
    private Quotes.QuoteView sentAsIs(Quotes.QuoteView draft) {
        return quotes.send(sales, draft.id(), quotes.get(sales, draft.id()).version());
    }

    /** An order line a supplement changes, to {@code cartons}. */
    private static com.stockflow.support.PricingRequests.Line change(String sku, int cartons, UUID orderLineId) {
        return new com.stockflow.support.PricingRequests.Line(sku, cartons, null, orderLineId);
    }

    /** The supplementary quote of {@code baseId}'s order, opened from a costed SUPPLEMENT request of {@code lines}. */
    private Quotes.QuoteView open(UUID baseId, List<com.stockflow.support.PricingRequests.Line> lines) {
        return drawnQuotes.openSupplement(sales, baseId, UUID.randomUUID(), null, lines);
    }

    /** The supplement priced as Sales write it (6.2): every line of its request at 3,000 a piece, its plate fees. */
    private Quotes.QuoteView priced(Quotes.QuoteView supplement, List<Quotes.Fee> fees) {
        java.util.Set<UUID> kept = new java.util.HashSet<>();
        supplement.supplement().lines().stream().filter(line -> "KEEP".equals(line.role()))
                .forEach(line -> kept.add(line.lineId()));
        List<Quotes.PricedLine> lines = supplement.lines().stream().filter(line -> !kept.contains(line.id()))
                .map(line -> new Quotes.PricedLine(line.id(), new BigDecimal("30000"), null, null)).toList();
        return quotes.edit(sales, supplement.id(), supplement.version(), new Quotes.PricedEdit(supplement.validUntil(),
                supplement.terms(), lines, fees, List.of()));
    }


    private <T> T asSales(Supplier<T> call) {
        return WithCurrentUser.call(sales, DataScope.ALL, call);
    }

    private static ErrorCode code(Throwable e) {
        assertThat(e).isInstanceOf(BusinessException.class);
        return ((BusinessException) e).errorCode();
    }

    private static List<Quotes.Tier> tiers() {
        return List.of(new Quotes.Tier(1, new BigDecimal("3000")));
    }

    private SendableQuotes sendable() {
        return new SendableQuotes(quotes);
    }

    /** A standard quote of {@code cartons} per SKU, each with its plate fee, sent, accepted as offered and converted. */
    private Quotes.QuoteView converted(Map<String, Integer> cartons) {
        List<Quotes.Line> lines = new ArrayList<>();
        List<Quotes.Fee> fees = new ArrayList<>();
        new java.util.TreeMap<>(cartons).forEach((sku, n) -> {
            lines.add(new Quotes.Line(sku, n, tiers()));
            fees.add(new Quotes.Fee(FeeKind.PLATE_FEE, sku, new BigDecimal("500000")));
        });
        Quotes.Draft draft = new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null, lines, null, fees);
        Quotes.QuoteView drafted = drawnQuotes.create(sales, customerId, draft);
        Quotes.QuoteView sent = sendable().send(sales, drafted.id(), drafted.version());
        Quotes.QuoteView accepted = acceptedAsSent(sent);
        Quotes.QuoteView done = quotes.convert(sales, accepted.id(), new Quotes.Conversion(accepted.version(), null,
                null));
        assertThat(status(done.convertedOrder().orderId())).isEqualTo(OrderStatus.DRAFT);
        return done;
    }

    /** Sent as it is, then accepted by the customer as offered. */
    private Quotes.QuoteView acceptedAsSent(Quotes.QuoteView quote) {
        Quotes.QuoteView sent = quote;
        if (quote.status() == QuoteStatus.DRAFT) {
            sent = sentAsIs(quote);
        }
        assertThat(sent.status()).isEqualTo(QuoteStatus.SENT);
        Quotes.QuoteView seen = quotes.get(portal, sent.id());
        Map<UUID, Integer> as = new LinkedHashMap<>();
        seen.lines().forEach(line -> as.put(line.id(), line.cartons()));
        return quotes.accept(portal, sent.id(), new Quotes.Acceptance(seen.version(), as));
    }

    private List<SalesContracts.Batch> oneBatch(UUID orderId) {
        return List.of(new SalesContracts.Batch(today.plusDays(21), today.plusDays(23), jdbc.queryForList(
                "SELECT id, cartons FROM ordering.order_line WHERE order_id = ? ORDER BY sku", orderId).stream()
                .map(row -> new SalesContracts.BatchLine((UUID) row.get("id"), (Integer) row.get("cartons")))
                .toList()));
    }

    private static List<SalesContracts.Installment> onSigning() {
        return List.of(new SalesContracts.Installment("Thanh toan khi ky", "ON_SIGNING", null, new BigDecimal("100"),
                0, null));
    }

    private SalesContracts.ContractView drawn(UUID orderId, List<SalesContracts.Batch> schedule) {
        return asSales(() -> contracts.create(sales, orderId, new SalesContracts.Draft(null, schedule, onSigning())));
    }

    private SalesContracts.ContractView signed(UUID orderId, SalesContracts.ContractView sent) {
        byte[] scan = TestPdfs.blank();
        return asSales(() -> contracts.sign(sales, orderId, sent.version(), IncomingFiles.sent(List.of(
                new FileUpload("signed.pdf", "application/pdf", scan.length, new ByteArrayInputStream(scan)))), today));
    }

    private OrderStatus status(UUID orderId) {
        return orders.findById(orderId).orElseThrow().status();
    }

    private UUID lineOf(UUID orderId, String sku) {
        return jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ? AND sku = ?", UUID.class,
                orderId, sku);
    }

    private Map<String, Integer> cartonsOf(UUID orderId) {
        Map<String, Integer> cartons = new LinkedHashMap<>();
        jdbc.queryForList("SELECT sku, cartons FROM ordering.order_line WHERE order_id = ?", orderId)
                .forEach(row -> cartons.put((String) row.get("sku"), (Integer) row.get("cartons")));
        return cartons;
    }
}
