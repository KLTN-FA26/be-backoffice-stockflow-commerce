package com.stockflow.order;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.error.NotFoundException;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.QuoteShippingFeeEstimateService;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.order.internal.service.RequoteService;
import com.stockflow.support.Await;
import com.stockflow.support.CostSheetRows;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.QuoteProjects;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.SendableQuotes;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * "Báo giá lại" (B3.1; BR-Q23; KE-HOACH 4.3; LUONG-NGHIEP-VU 3.4) through {@link RequoteService}, on a customer of the
 * test's own - two SKUs produced before, quoted, sent (their costs entered as the send asks) and accepted - and on the
 * demo customer Trà Sữa Mây's converted quote and delivered order (V20261128000200).
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000"})
class RequoteIntegrationTest {

    /** Trà Sữa Mây (V20261128000200): three orders sold, its cup at 1,300 a piece on each. */
    private static final UUID TSM = DemoData.demoId("demo:history:customer:TSM");
    private static final String TSM_SKU = "LY-GIAY-DEMO-12OZ-TSM";

    @Autowired RequoteService requotes;
    @Autowired Quotes quotes;
    @Autowired QuoteShippingFeeEstimateService budgets;
    @Autowired CustomerService customers;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationContext context;

    private CurrentUser sales;
    private CurrentUser portal;
    private UUID customer;
    private CustomerSkuRows.Issued a;
    private CustomerSkuRows.Issued b;

    @BeforeEach
    void setUp() {
        sales = staff(Role.SALES_STAFF);
        UUID portalUser = tx.execute(s -> ReferenceRows.user(entityManager));
        portal = new CurrentUser(portalUser, "portal-" + portalUser, Set.of(Role.CUSTOMER), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", portalUser,
                customer));
        a = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10);
        b = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10);
    }

    // ------------------------------------------------------------------------------------------------ fixtures

    private CurrentUser staff(Role role) {
        UUID id = tx.execute(s -> ReferenceRows.user(entityManager));
        return new CurrentUser(id, role.name().toLowerCase(Locale.ROOT) + "-" + id, Set.of(role), Set.of(),
                DataScope.ALL, Set.of(), Set.of());
    }

    private SendableQuotes sendable() {
        return new SendableQuotes(quotes, budgets, customers, jdbc, tx, entityManager);
    }

    /** Line 1: 3 cartons of A at 3,000 a piece from 2 cartons; line 2: 5 cartons of B at 2,500 from 1. */
    private Quotes.QuoteView sent() {
        Quotes.Draft draft = new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), "Gia chua gom VAT", List.of(
                new Quotes.Line(a.sku(), 3, List.of(new Quotes.Tier(2, new BigDecimal("3000")))),
                new Quotes.Line(b.sku(), 5, List.of(new Quotes.Tier(1, new BigDecimal("2500"))))));
        Quotes.QuoteView created = quotes.create(sales, QuoteProjects.create(jdbc, UUID.randomUUID(), customer, draft));
        return sendable().send(sales, created.id(), created.version());
    }

    private Quotes.QuoteView accepted() {
        Quotes.QuoteView sent = sent();
        assertThat(sent.status()).isEqualTo(QuoteStatus.SENT);
        return quotes.accept(portal, sent.id(), new Quotes.Acceptance(sent.version(), Map.of(
                sent.lines().get(0).id(), 3, sent.lines().get(1).id(), 5)));
    }

    private RequoteService.Requoted requote(UUID fromQuote) {
        return requotes.requote(sales, new RequoteService.Command(fromQuote, null, UUID.randomUUID(), null));
    }

    private static BigDecimal price(Quotes.LineView line) {
        assertThat(line.tiers()).hasSize(1);
        return line.tiers().getFirst().unitPrice();
    }

    private int quotesOf(UUID customerId) {
        return jdbc.queryForObject("SELECT count(*) FROM ordering.quote WHERE customer_id = ?", Integer.class,
                customerId);
    }

    private static void assertRefused(Throwable thrown, String reason) {
        assertThat(thrown).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.errorCode()).isEqualTo(ErrorCode.REQUOTE_SOURCE_INVALID);
            assertThat(e.details()).containsEntry("reason", reason);
        });
    }

    private static LocalDate today() {
        return LocalDate.now(BusinessCalendar.ZONE);
    }

    // ------------------------------------------------------------------------------------------------ tests

    @Test
    @DisplayName("An accepted quote drawn up again: a new DRAFT of the same customer and project, every line at its "
            + "cartons and last time's price, naming its source, no plate fee for SKUs produced before")
    void acceptedQuoteDrawnUpAgain() {
        Quotes.QuoteView source = accepted();

        RequoteService.Requoted done = requote(source.id());

        Quotes.QuoteView draft = done.quote();
        assertThat(draft.id()).isNotEqualTo(source.id());
        assertThat(draft.status()).isEqualTo(QuoteStatus.DRAFT);
        assertThat(draft.customerId()).isEqualTo(customer);
        assertThat(draft.projectId()).isEqualTo(source.projectId());
        assertThat(draft.terms()).isEqualTo("Gia chua gom VAT");
        assertThat(draft.lines()).extracting(Quotes.LineView::sku).containsExactly(a.sku(), b.sku());
        assertThat(draft.lines()).extracting(Quotes.LineView::cartons).containsExactly(3, 5);
        assertThat(price(draft.lines().get(0))).isEqualByComparingTo("3000");
        assertThat(price(draft.lines().get(1))).isEqualByComparingTo("2500");
        assertThat(draft.fees()).noneMatch(f -> f.kind() == FeeKind.PLATE_FEE);
        assertThat(done.openedCostRequests()).isEmpty();
        assertThat(done.belowFloorLines()).isEmpty();
        assertThat(done.replayed()).isFalse();
        assertThat(jdbc.queryForMap("SELECT requoted_from_quote_id, requoted_from_order_id FROM ordering.quote "
                + "WHERE id = ?", draft.id())).containsEntry("requoted_from_quote_id", source.id())
                .containsEntry("requoted_from_order_id", null);
        // The source is only read.
        assertThat(quotes.get(sales, source.id()).status()).isEqualTo(QuoteStatus.ACCEPTED);
        assertThat(quotes.get(sales, source.id()).version()).isEqualTo(source.version());
    }

    @Test
    @DisplayName("A price agreed last time now below the floor is kept and flagged, in the answer and in the draft's "
            + "price check - never raised")
    void oldPriceBelowTheNewFloorIsFlagged() {
        Quotes.QuoteView source = accepted();
        // The cost of A went up to 2,900 a piece: whatever pair applies (10 % at least), its floor is above 3,000.
        CostSheetRows.cover(jdbc, tx, entityManager, a.sku(), 2_900);

        RequoteService.Requoted done = requote(source.id());

        assertThat(done.belowFloorLines()).singleElement().satisfies(line -> {
            assertThat(line.lineNo()).isEqualTo(1);
            assertThat(line.sku()).isEqualTo(a.sku());
            assertThat(line.cartons()).isEqualTo(3);
            assertThat(line.unitPrice()).isEqualByComparingTo("3000");
            assertThat(line.floorUnitPrice()).isGreaterThanOrEqualTo(BigDecimal.valueOf(3_190));
            assertThat(line.suggestedUnitPrice()).isGreaterThan(line.floorUnitPrice());
        });
        assertThat(price(done.quote().lines().get(0))).isEqualByComparingTo("3000");
        BigDecimal floor = done.belowFloorLines().getFirst().floorUnitPrice();
        Quotes.PriceCheckView check = quotes.get(sales, done.quote().id()).priceCheck();
        assertThat(check.needsApproval()).isTrue();
        assertThat(check.lines().get(0).tiers()).singleElement().satisfies(tier -> {
            assertThat(tier.verdict()).isEqualTo("BELOW_FLOOR");
            assertThat(tier.floorUnitPrice()).isEqualByComparingTo(floor);
        });
        assertThat(check.lines().get(1).tiers()).extracting(Quotes.PriceCheckTier::verdict)
                .doesNotContain("BELOW_FLOOR");

        // SOAT-CODE-11 #2: a replay names the draft's own lines below the floor, as its price check reads them.
        RequoteService.Requoted replay = requotes.requote(sales, new RequoteService.Command(source.id(), null,
                requestIdOf(done.quote().id()), null));
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.belowFloorLines()).singleElement().satisfies(line -> {
            assertThat(line.lineNo()).isEqualTo(1);
            assertThat(line.unitPrice()).isEqualByComparingTo("3000");
            assertThat(line.floorUnitPrice()).isEqualByComparingTo(floor);
        });
    }

    @Test
    @DisplayName("SOAT-CODE-11 #2: a retry with the same request id answers its draft although the source changed "
            + "since (a SKU blocked); the same id with another source is IDEMPOTENCY_KEY_REUSED")
    void aRetryIsAnsweredFirst() {
        Quotes.QuoteView source = accepted();
        UUID key = UUID.randomUUID();
        RequoteService.Requoted first = requotes.requote(sales, new RequoteService.Command(source.id(), null, key,
                null));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.customer_skus SET status = 'BLOCKED' WHERE sku = ?",
                b.sku()));

        RequoteService.Requoted retry = requotes.requote(sales, new RequoteService.Command(source.id(), null, key,
                customer));

        assertThat(retry.replayed()).isTrue();
        assertThat(retry.quote().id()).isEqualTo(first.quote().id());
        assertThat(retry.openedCostRequests()).isEmpty();
        assertThat(catchThrowable(() -> requotes.requote(sales, new RequoteService.Command(null,
                Identifiers.newId(), key, null)))).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.IDEMPOTENCY_KEY_REUSED));
        // Without the retry, the changed source is refused as before.
        assertRefused(catchThrowable(() -> requote(source.id())), "SKU_INACTIVE");
    }

    private UUID requestIdOf(UUID quoteId) {
        return jdbc.queryForObject("SELECT request_id FROM ordering.quote WHERE id = ?", UUID.class, quoteId);
    }

    @Test
    @DisplayName("A SKU whose cost has expired: its line left unpriced and a pricing request opened once - drawn up "
            + "again, the same request takes the new draft; the same request id opens nothing more")
    void expiredCostOpensOnePricingRequest() {
        Quotes.QuoteView source = accepted();
        UUID accountant = tx.execute(s -> ReferenceRows.user(entityManager));
        CostSheetRows.sheet(jdbc, tx, b.sku(), accountant, today().minusDays(40), today().minusDays(10),
                new long[][] {{1, 1_666}});
        UUID key = UUID.randomUUID();

        RequoteService.Requoted first = requotes.requote(sales, new RequoteService.Command(source.id(), null, key,
                customer));

        Quotes.LineView lineB = first.quote().lines().get(1);
        assertThat(lineB.sku()).isEqualTo(b.sku());
        assertThat(lineB.cartons()).isEqualTo(5);
        assertThat(lineB.tiers()).isEmpty();
        assertThat(price(first.quote().lines().get(0))).isEqualByComparingTo("3000");
        assertThat(first.openedCostRequests()).singleElement().satisfies(r -> {
            assertThat(r.sku()).isEqualTo(b.sku());
            assertThat(r.cartons()).containsExactly(5);
            assertThat(r.status()).isEqualTo("OPEN");
            assertThat(r.dueAt()).isNotNull();
        });
        assertThat(openRequests(b.sku())).isEqualTo(1);
        assertThat(sourcesNaming(first.quote().id())).isEqualTo(1);
        assertThat(jdbc.queryForMap("SELECT kind, requested_by FROM ordering.cost_request_source WHERE quote_id = ?",
                first.quote().id())).as("THIET-KE c.8: the requote's own source, naming who drew it up")
                .containsEntry("kind", "REQUOTE").containsEntry("requested_by", sales.userId());

        RequoteService.Requoted second = requote(source.id());
        assertThat(second.quote().id()).isNotEqualTo(first.quote().id());
        assertThat(second.openedCostRequests()).singleElement()
                .satisfies(r -> assertThat(r.id()).isEqualTo(first.openedCostRequests().getFirst().id()));
        assertThat(openRequests(b.sku())).isEqualTo(1);
        assertThat(sourcesNaming(second.quote().id())).isEqualTo(1);

        RequoteService.Requoted replay = requotes.requote(sales, new RequoteService.Command(source.id(), null, key,
                customer));
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.quote().id()).isEqualTo(first.quote().id());
        assertThat(replay.openedCostRequests()).isEmpty();
        assertThat(sourcesNaming(first.quote().id())).isEqualTo(1);
        assertThat(openRequests(b.sku())).isEqualTo(1);
    }

    @Test
    @DisplayName("A SKU of the source no longer active: REQUOTE_SOURCE_INVALID SKU_INACTIVE naming it, nothing written")
    void inactiveSkuRefusesTheSource() {
        Quotes.QuoteView source = accepted();
        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.customer_skus SET status = 'BLOCKED' WHERE sku = ?",
                b.sku()));
        int before = quotesOf(customer);

        Throwable thrown = catchThrowable(() -> requote(source.id()));

        assertRefused(thrown, "SKU_INACTIVE");
        assertThat(((BusinessException) thrown).details()).containsEntry("skus", List.of(b.sku()));
        assertThat(quotesOf(customer)).isEqualTo(before);
    }

    @Test
    @DisplayName("Another customer's source, or one of a customer another salesperson looks after: OTHER_CUSTOMER")
    void otherCustomersSourceIsRefused() {
        Quotes.QuoteView source = accepted();
        UUID other = tx.execute(s -> ReferenceRows.customer(entityManager));

        assertRefused(catchThrowable(() -> requotes.requote(sales, new RequoteService.Command(source.id(), null,
                UUID.randomUUID(), other))), "OTHER_CUSTOMER");

        SalesOwners owners = new SalesOwners(context);
        owners.own(customer, owners.salesperson());
        int before = quotesOf(customer);
        assertRefused(catchThrowable(() -> requote(source.id())), "OTHER_CUSTOMER");
        assertThat(quotesOf(customer)).isEqualTo(before);
    }

    @Test
    @DisplayName("Only an accepted or converted quote: a sent or draft one is NOT_ACCEPTED, a cancelled one CANCELLED; an "
            + "unknown source 404; none or both sources 400; a portal customer 403")
    void sourceStates() {
        Quotes.QuoteView sent = sent();
        assertRefused(catchThrowable(() -> requote(sent.id())), "NOT_ACCEPTED");
        Quotes.QuoteView draft = quotes.create(sales, QuoteProjects.create(jdbc, UUID.randomUUID(), customer,
                new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null, List.of(new Quotes.Line(a.sku(), 2,
                        List.of(new Quotes.Tier(1, new BigDecimal("3000"))))))));
        assertRefused(catchThrowable(() -> requote(draft.id())), "NOT_ACCEPTED");
        Quotes.QuoteView cancelled = quotes.cancel(sales, draft.id(), draft.version(), "Khach doi y");
        assertThat(cancelled.status()).isEqualTo(QuoteStatus.CANCELLED);
        assertRefused(catchThrowable(() -> requote(draft.id())), "CANCELLED");

        assertThat(catchThrowable(() -> requote(Identifiers.newId()))).isInstanceOf(NotFoundException.class);
        assertThat(catchThrowable(() -> requotes.requote(sales, new RequoteService.Command(null,
                Identifiers.newId(), UUID.randomUUID(), null)))).isInstanceOf(NotFoundException.class);
        assertThat(catchThrowable(() -> requotes.requote(sales, new RequoteService.Command(null, null,
                UUID.randomUUID(), null)))).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
        assertThat(catchThrowable(() -> requotes.requote(sales, new RequoteService.Command(sent.id(),
                Identifiers.newId(), UUID.randomUUID(), null)))).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
        assertThat(catchThrowable(() -> requotes.requote(portal, new RequoteService.Command(sent.id(), null,
                UUID.randomUUID(), null)))).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.FORBIDDEN));
    }

    @Test
    @DisplayName("The demo customer's delivered order and converted quote drawn up again: 35 and 40 cartons at 1,300, "
            + "the price of its latest signed contract, the plate fee exactly as the plate-fee rule decides, the source "
            + "named")
    void demoOrderAndConvertedQuote() {
        CurrentUser manager = tsmSales();
        UUID order = DemoData.demoId("demo:history:order:O08");
        UUID project = jdbc.queryForObject("SELECT project_id FROM ordering.quote WHERE converted_order_id = ?",
                UUID.class, order);

        RequoteService.Requoted fromOrder = requotes.requote(manager, new RequoteService.Command(null, order,
                UUID.randomUUID(), TSM));

        Quotes.QuoteView draft = fromOrder.quote();
        assertThat(draft.customerId()).isEqualTo(TSM);
        assertThat(draft.projectId()).isEqualTo(project);
        assertThat(draft.lines()).singleElement().satisfies(line -> {
            assertThat(line.sku()).isEqualTo(TSM_SKU);
            assertThat(line.cartons()).isEqualTo(35);
            assertThat(price(line)).isEqualByComparingTo("1300");
        });
        // Since B2.5 the fee follows the SKU's plate sets, not "produced before": the requote copies no fee line and the
        // draft carries what the rule requires of the demo's backfilled set (THIET-KE c.13) - no more, no less.
        List<String> required = quotes.get(manager, draft.id()).priceCheck().plateFees().stream()
                .filter(check -> "REQUIRED".equals(check.decision())).map(Quotes.PlateFeeCheck::sku).toList();
        assertThat(draft.fees()).filteredOn(f -> f.kind() == FeeKind.PLATE_FEE).extracting(Quotes.FeeView::sku)
                .containsExactlyElementsOf(required);
        assertThat(fromOrder.openedCostRequests()).isEmpty();
        assertThat(fromOrder.belowFloorLines()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT requoted_from_order_id FROM ordering.quote WHERE id = ?", UUID.class,
                draft.id())).isEqualTo(order);

        UUID quoteO01 = DemoData.demoId("demo:history:quote:O01");
        RequoteService.Requoted fromQuote = requotes.requote(manager, new RequoteService.Command(quoteO01, null,
                UUID.randomUUID(), null));
        assertThat(fromQuote.quote().lines()).singleElement().satisfies(line -> {
            assertThat(line.cartons()).isEqualTo(40);
            assertThat(price(line)).isEqualByComparingTo("1300");
        });
        assertThat(jdbc.queryForObject("SELECT requoted_from_quote_id FROM ordering.quote WHERE id = ?", UUID.class,
                fromQuote.quote().id())).isEqualTo(quoteO01);
    }

    @Test
    @DisplayName("A requote's pricing request follows its draft like any quote source: the draft cancelled, the source "
            + "is withdrawn and the request left with none is cancelled")
    void aRequoteSourceIsWithdrawnWithItsDraft() {
        Quotes.QuoteView source = accepted();
        UUID accountant = tx.execute(s -> ReferenceRows.user(entityManager));
        CostSheetRows.sheet(jdbc, tx, b.sku(), accountant, today().minusDays(40), today().minusDays(10),
                new long[][] {{1, 1_666}});
        RequoteService.Requoted done = requote(source.id());
        UUID requestId = done.openedCostRequests().getFirst().id();
        assertThat(sourcesNaming(done.quote().id())).isEqualTo(1);

        Quotes.QuoteView draft = quotes.get(sales, done.quote().id());
        quotes.cancel(sales, draft.id(), draft.version(), "Khach khong dat nua");

        Await.until("the requote's source withdrawn", Duration.ofSeconds(20),
                () -> sourcesNaming(done.quote().id()) == 0);
        Await.until("the request with no source cancelled", Duration.ofSeconds(20),
                () -> "CANCELLED".equals(jdbc.queryForObject("SELECT status FROM ordering.cost_request WHERE id = ?",
                        String.class, requestId)));
    }

    @Test
    @DisplayName("B2.5 on a requote: a SKU whose plates must be made again gets the plate fee its draft requires, at "
            + "the remake's cost; a SKU with usable plates gets none")
    void aRequoteFollowsThePlateFeeRule() {
        Quotes.QuoteView source = accepted();
        UUID worn = jdbc.queryForObject("""
                SELECT s.id FROM ordering.plate_set s JOIN ordering.plate_set_sku p ON p.plate_set_id = s.id
                 WHERE p.sku = ? AND s.status <> 'RETIRED'""", UUID.class, a.sku());
        UUID remake = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
                    VALUES (gen_random_uuid(), ?, 'RETIRED', 'worn out', ?, NOW())""", worn, sales.userId());
            jdbc.update("UPDATE ordering.plate_set SET status = 'RETIRED', retired_kind = 'WORN', retired_reason = "
                    + "'worn out', retired_by = ?, retired_at = NOW() WHERE id = ?", sales.userId(), worn);
            jdbc.update("""
                    INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause,
                                                    company_borne, based_on_set_id, status, entered_by, entered_at)
                    SELECT ?, s.method_code, 'REUSABLE', 4, 900000, 'REMAKE_WORN', FALSE, s.id, 'NOT_MADE', ?, NOW()
                      FROM ordering.plate_set s WHERE s.id = ?""", remake, sales.userId(), worn);
            jdbc.update("INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku) SELECT ?, c.id, c.sku "
                    + "FROM product.customer_skus c WHERE c.sku = ?", remake, a.sku());
            jdbc.update("""
                    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_after, changed_by, changed_at)
                    VALUES (gen_random_uuid(), ?, 'CREATED', 900000, ?, NOW())""", remake, sales.userId());
        });

        Quotes.QuoteView draft = requote(source.id()).quote();

        assertThat(draft.fees()).filteredOn(f -> f.kind() == FeeKind.PLATE_FEE).singleElement().satisfies(fee -> {
            assertThat(fee.sku()).isEqualTo(a.sku());
            assertThat(fee.amount()).as("prefilled with the remake's cost").isEqualByComparingTo("900000");
        });
        assertThat(quotes.get(sales, draft.id()).priceCheck().plateFees()).satisfiesExactlyInAnyOrder(
                check -> {
                    assertThat(check.sku()).isEqualTo(a.sku());
                    assertThat(check.decision()).isEqualTo("REQUIRED");
                    assertThat(check.reason()).isEqualTo("REMAKE");
                },
                check -> {
                    assertThat(check.sku()).isEqualTo(b.sku());
                    assertThat(check.decision()).isEqualTo("REFUSED");
                    assertThat(check.reason()).isEqualTo("USABLE_SET");
                });
    }

    @Test
    @DisplayName("SOAT-CODE-11 #3: an order amended by a supplement is drawn up again from its lines in force - from "
            + "its base quote, from the supplement itself, or from the order; a supplement not applied is refused "
            + "naming its base")
    void anAmendedOrderIsDrawnUpFromItsLinesInForce() {
        CurrentUser seller = tsmSales();
        UUID order = DemoData.demoId("demo:history:order:O08");
        UUID base = DemoData.demoId("demo:history:quote:O08");
        UUID applied = Identifiers.newId();
        UUID pending = Identifiers.newId();
        List<RequoteService.Requoted> drawn = new java.util.ArrayList<>();
        Throwable[] refusal = new Throwable[1];
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            // BS1 applied: CONVERTED into O08, whose line it rewrote to 45 cartons at 1,400 (Order.amend).
            supplement(applied, base, 1, "CONVERTED");
            jdbc.update("UPDATE ordering.order_line SET cartons = 45, quantity = 45000, unit_price = 1400, "
                    + "tax_amount = 6300000 WHERE order_id = ?", order);
            // BS2 accepted but not applied (a supplement is applied with its acceptance; a row the flow never leaves).
            supplement(pending, base, 2, "ACCEPTED");
            for (RequoteService.Command command : List.of(
                    new RequoteService.Command(base, null, UUID.randomUUID(), TSM),
                    new RequoteService.Command(applied, null, UUID.randomUUID(), TSM),
                    new RequoteService.Command(null, order, UUID.randomUUID(), TSM))) {
                drawn.add(requotes.requote(seller, command));
            }
            refusal[0] = catchThrowable(() -> requotes.requote(seller, new RequoteService.Command(pending, null,
                    UUID.randomUUID(), TSM)));
            s.setRollbackOnly();
        });
        assertThat(drawn).allSatisfy(done -> assertThat(done.quote().lines()).singleElement().satisfies(line -> {
            assertThat(line.sku()).isEqualTo(TSM_SKU);
            assertThat(line.cartons()).isEqualTo(45);
            assertThat(price(line)).isEqualByComparingTo("1400");
        }));
        assertThat(drawn.get(1).quote().requotedFrom()).isEqualTo(new Quotes.RequotedFromView(applied, null));
        assertThat(drawn.get(2).quote().requotedFrom()).isEqualTo(new Quotes.RequotedFromView(null, order));
        assertRefused(refusal[0], "NOT_ACCEPTED");
        assertThat(((BusinessException) refusal[0]).details()).containsEntry("baseQuoteId", base);
    }

    /** A supplement of {@code base} in {@code status}, its line the base's cup at 45 cartons and 1,400
     * (written as an ADD line: a CHANGE line's before-columns are not this test's subject). */
    private void supplement(UUID id, UUID base, int number, String status) {
        boolean converted = "CONVERTED".equals(status);
        jdbc.update("""
                INSERT INTO ordering.quote
                SELECT (jsonb_populate_record(NULL::ordering.quote, to_jsonb(q) || jsonb_build_object(
                           'id', ?::uuid, 'quote_number', q.quote_number || '-BS' || ?, 'request_id', ?::uuid,
                           'kind', 'SUPPLEMENT', 'base_quote_id', q.id, 'amends_order_id', q.converted_order_id,
                           'supplement_no', ?, 'status', ?, 'converted_at', CASE WHEN ? THEN NOW() END,
                           'converted_order_id', CASE WHEN ? THEN q.converted_order_id END,
                           'requoted_from_quote_id', NULL, 'requoted_from_order_id', NULL))).*
                  FROM ordering.quote q WHERE q.id = ?""", id, number, Identifiers.newId(), number, status, converted,
                converted, base);
        jdbc.update("""
                INSERT INTO ordering.quote_line
                SELECT (jsonb_populate_record(NULL::ordering.quote_line, to_jsonb(l) || jsonb_build_object(
                           'id', ?::uuid, 'quote_id', ?::uuid, 'line_role', 'ADD', 'cartons', 45,
                           'accepted_cartons', 45, 'accepted_unit_price', 1400))).*
                  FROM ordering.quote_line l WHERE l.quote_id = ?""", Identifiers.newId(), id, base);
        jdbc.update("INSERT INTO ordering.quote_price_tier (quote_line_id, min_quantity, unit_price) "
                + "SELECT l.id, 20, 1400 FROM ordering.quote_line l WHERE l.quote_id = ?", id);
    }

    /** The salesperson looking after Trà Sữa Mây in the demo (any one when it has no owner). */
    private CurrentUser tsmSales() {
        UUID owner = jdbc.queryForObject("SELECT CASE WHEN sales_owner_state = 'ASSIGNED' THEN sales_owner_id END "
                + "FROM customer.customer WHERE id = ?", UUID.class, TSM);
        return owner == null ? staff(Role.SALES_STAFF) : SalesOwners.caller(owner, Role.SALES_STAFF);
    }

    private int openRequests(String sku) {
        return jdbc.queryForObject("SELECT count(*) FROM ordering.cost_request WHERE sku = ? AND status = 'OPEN'",
                Integer.class, sku);
    }

    private int sourcesNaming(UUID quoteId) {
        return jdbc.queryForObject("SELECT count(*) FROM ordering.cost_request_source WHERE quote_id = ? "
                + "AND withdrawn_at IS NULL", Integer.class, quoteId);
    }
}
