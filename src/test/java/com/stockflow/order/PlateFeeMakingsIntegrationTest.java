package com.stockflow.order;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveAddressCommand;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.PlateCostsBorne;
import com.stockflow.order.internal.domain.PlateRetiredKind;
import com.stockflow.order.internal.domain.PlateSetCause;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.PlateSetService;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.support.Await;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PlateSetRows;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.QuoteProjects;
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
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * SOAT-CODE-8 / SOAT-CODE-9 / SOAT-LUONG-A A2 against the real database, through the real paths: a fee given back by an
 * order cancelled before production tells the orders still printing with the plates, and the next quote pays it (the
 * company bearing it meanwhile, for the margin report); a cost never entered is no cost and holds the quote back; a
 * prefilled fee follows a corrected cost while a typed one is kept; a revision on a base made again that nobody pays
 * for charges both makings, each recorded on its order; the coordinator cannot make the company bear expired plates
 * by a flag. Security is off here: the caller is passed in.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false"})
class PlateFeeMakingsIntegrationTest {

    private static final Duration ASYNC = Duration.ofSeconds(20);
    private static final BigDecimal KEPT_COST = new BigDecimal("1500000");
    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");

    @Autowired Quotes quotes;
    @Autowired com.stockflow.order.internal.service.QuoteShippingFeeEstimateService freightBudgets;
    @Autowired CustomerService customers;
    @Autowired OrderService orders;
    @Autowired PlateSetService plateSets;
    @Autowired PlateCostsBorne borne;
    @Autowired com.stockflow.order.internal.service.QuoteSupplementService supplements;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;

    private CurrentUser sales;
    private CurrentUser portal;
    private UUID coordinator;
    private UUID customerId;

    @BeforeEach
    void setUp() {
        sales = staff(Role.SALES_STAFF);
        coordinator = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID portalUser = tx.execute(s -> ReferenceRows.user(entityManager));
        portal = new CurrentUser(portalUser, "portal-" + portalUser, Set.of(Role.CUSTOMER), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        customerId = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, phone, status, version, created_at)
                VALUES (?, ?, 'Cong ty Khuon Lan Hai', ?, '0901234567', 'ACTIVE', 0, NOW())""",
                customerId, portalUser, "makings-" + customerId + "@example.com"));
        customers.addAddress(customerId, sales.userId(), true, new SaveAddressCommand("SHIPPING", "Nguyen Van A",
                "0901234567", "1 Le Loi", null, "26734", "Ben Nghe", "79", "Ho Chi Minh", "VN", null, true, null));
    }

    private CurrentUser staff(Role role) {
        UUID id = tx.execute(s -> ReferenceRows.user(entityManager));
        return new CurrentUser(id, role.name().toLowerCase() + "-" + id, Set.of(role), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
    }

    private CustomerSkuRows.Issued sku(boolean produced) {
        return CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 10, "STANDARD", produced);
    }

    private String newDesign() {
        String sku = sku(false).sku();
        tx.executeWithoutResult(s -> PlateSetRows.notMade(jdbc, sku));
        return sku;
    }

    private UUID liveSetOf(String sku) {
        return jdbc.queryForObject("""
                SELECT s.id FROM ordering.plate_set s JOIN ordering.plate_set_sku p ON p.plate_set_id = s.id
                 WHERE p.sku = ? AND s.status <> 'RETIRED' ORDER BY s.entered_at DESC, s.id DESC LIMIT 1""",
                UUID.class, sku);
    }

    private UUID feeOrderOf(UUID setId) {
        return jdbc.queryForObject("SELECT fee_order_id FROM ordering.plate_set WHERE id = ?", UUID.class, setId);
    }

    private long versionOf(UUID setId) {
        return jdbc.queryForObject("SELECT version FROM ordering.plate_set WHERE id = ?", Long.class, setId);
    }

    private UUID producer() {
        return jdbc.queryForObject("SELECT id FROM ordering.producer WHERE status = 'ACTIVE' ORDER BY code, id LIMIT 1",
                UUID.class);
    }

    private Quotes.Draft draft(String sku, List<Quotes.Fee> fees) {
        return new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null,
                List.of(new Quotes.Line(sku, 3, List.of(new Quotes.Tier(2, new BigDecimal("3000"))))), null, fees);
    }

    private Quotes.QuoteView drafted(String sku, List<Quotes.Fee> fees) {
        return quotes.create(sales, QuoteProjects.create(jdbc, UUID.randomUUID(), customerId, draft(sku, fees)));
    }

    private SendableQuotes sendable() {
        return new SendableQuotes(quotes, freightBudgets, customers, jdbc, tx, entityManager);
    }

    private Quotes.QuoteView accepted(Quotes.QuoteView draft) {
        Quotes.QuoteView sent = sendable().send(sales, draft.id(), quotes.get(sales, draft.id()).version());
        assertThat(sent.status()).isEqualTo(QuoteStatus.SENT);
        return quotes.accept(portal, sent.id(), new Quotes.Acceptance(quotes.get(portal, sent.id()).version(),
                Map.of()));
    }

    private UUID converted(Quotes.QuoteView accepted) {
        return quotes.convert(sales, accepted.id(), new Quotes.Conversion(accepted.version(), null, null))
                .convertedOrder().orderId();
    }

    private static ErrorCode code(Throwable e) {
        return ((BusinessException) e).errorCode();
    }

    private BigDecimal plateFeeOf(UUID quoteId) {
        return jdbc.queryForObject("SELECT amount FROM ordering.quote_fee_line WHERE quote_id = ? AND kind = "
                + "'PLATE_FEE'", BigDecimal.class, quoteId);
    }

    @Test
    @DisplayName("8-BLOCKER: an order cancelled before production gives the fee back - the orders still printing with "
            + "the plates are told at once, production is not held, the company bears the making until the next "
            + "quote carries it")
    void aFeeGivenBackIsToldAndChargedOnTheNextQuote() {
        String sku = newDesign();
        UUID set = liveSetOf(sku);
        Quotes.QuoteView second = drafted(sku, List.of());
        UUID carrying = converted(accepted(drafted(sku, List.of())));
        Quotes.QuoteView withoutFee = quotes.edit(sales, second.id(), second.version(), draft(sku, List.of()));
        assertThat(withoutFee.fees()).as("the making is carried by the first order").isEmpty();
        UUID stillPrinting = converted(accepted(withoutFee));
        assertThat(feeOrderOf(set)).isEqualTo(carrying);

        WithCurrentUser.run(sales, DataScope.ALL, () -> orders.cancel(carrying, "customer changed their mind"));
        Await.until("the making given back", ASYNC, () -> feeOrderOf(set) == null);
        Await.until("the orders still printing with the plates told", ASYNC, () -> jdbc.queryForObject("""
                SELECT count(DISTINCT dedupe_key) FROM notification.user_notification WHERE dedupe_key IN (?, ?)""",
                Integer.class, "plate-making-unpaid:" + set + ":" + stillPrinting,
                "plate-making-unpaid:" + set + ":" + stillPrinting + ":managers") == 2);
        assertThat(jdbc.queryForList("SELECT title || coalesce(body, '') FROM notification.user_notification "
                + "WHERE dedupe_key LIKE ?", String.class, "plate-making-unpaid:" + set + "%"))
                .as("no plate cost in what Sales read").allSatisfy(text -> assertThat(text).doesNotContain("1500000")
                        .doesNotContain("1.500.000"));

        // Production of the order still printing goes on: the plates are made with no order paying for them.
        LocalDate today = LocalDate.now(VIETNAM);
        tx.executeWithoutResult(s -> PlateSetRows.made(jdbc, set, producer(), today));
        assertThat(borne.madeBetween(today, today)).filteredOn(r -> r.plateSetId().equals(set)).singleElement()
                .satisfies(r -> {
                    assertThat(r.kind()).isEqualTo(PlateCostsBorne.Kind.NO_ORDER_CARRIES);
                    assertThat(r.amount()).isEqualByComparingTo(KEPT_COST);
                    assertThat(r.skus()).containsExactly(sku);
                });

        Quotes.QuoteView next = drafted(sku, List.of());
        assertThat(next.priceCheck().plateFees().getFirst().reason()).isEqualTo("UNPAID_MAKING");
        assertThat(next.fees()).as("the fee is required again, prefilled").singleElement()
                .satisfies(fee -> assertThat(fee.amount()).isEqualByComparingTo(KEPT_COST));
        UUID payer = converted(accepted(next));
        assertThat(feeOrderOf(set)).as("the next order carries the making").isEqualTo(payer);
        assertThat(borne.madeBetween(today, today)).as("no longer the company's")
                .noneMatch(r -> r.plateSetId().equals(set));
        assertThat(drafted(sku, List.of()).fees()).as("charged once").isEmpty();
    }

    @Test
    @DisplayName("8-#3: plates nobody entered a cost for are no cost, not 0 - the quote is held back until the "
            + "coordinator enters it, then the fee is that cost")
    void aCostNeverEnteredHoldsTheQuote() {
        CustomerSkuRows.Issued issued = sku(false);
        String sku = issued.sku();
        UUID set = tx.execute(s -> PlateSetRows.backfilledWithNoCost(jdbc, issued.id()));
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.plate_set SET cost = 0 WHERE id = ?", set))).as("never 0")
                .hasMessageContaining("ck_plate_set_cost");

        Quotes.QuoteView draft = drafted(sku, List.of());
        assertThat(draft.fees()).as("nothing to prefill from").isEmpty();
        assertThat(draft.priceCheck().plateFees().getFirst().reason()).isEqualTo("PLATE_COST_MISSING");
        assertThatThrownBy(() -> sendable().send(sales, draft.id(), draft.version())).satisfies(e -> {
            assertThat(code(e)).isEqualTo(ErrorCode.QUOTE_PRICING_NOT_READY);
            assertThat(((BusinessException) e).details().toString()).contains("PLATE_COST_MISSING");
        });

        plateSets.correctCost(set, versionOf(set), new BigDecimal("700000"), "cost of the plates on file", coordinator);
        Quotes.QuoteView edited = quotes.edit(sales, draft.id(), draft.version(), draft(sku, List.of()));
        assertThat(edited.fees()).singleElement().satisfies(fee ->
                assertThat(fee.amount()).isEqualByComparingTo("700000"));
        UUID orderId = converted(accepted(edited));
        assertThat(feeOrderOf(set)).isEqualTo(orderId);
    }

    @Test
    @DisplayName("8-#2: the coordinator corrects the cost - a fee left as prefilled follows it at sending, a fee Sales "
            + "typed is kept and judged against the new floor")
    void aPrefilledFeeFollowsTheCostATypedOneIsKept() {
        String prefilledSku = newDesign();
        UUID prefilledSet = liveSetOf(prefilledSku);
        Quotes.QuoteView prefilled = drafted(prefilledSku, List.of());
        assertThat(plateFeeOf(prefilled.id())).isEqualByComparingTo(KEPT_COST);
        plateSets.correctCost(prefilledSet, versionOf(prefilledSet), new BigDecimal("1800000"), "quote of the workshop",
                coordinator);
        Quotes.QuoteView sent = sendable().send(sales, prefilled.id(), quotes.get(sales, prefilled.id()).version());
        assertThat(sent.status()).as("at the cost of now: no review").isEqualTo(QuoteStatus.SENT);
        assertThat(plateFeeOf(sent.id())).isEqualByComparingTo("1800000");
        assertThat(jdbc.queryForObject("SELECT plate_cost FROM ordering.quote_fee_line WHERE quote_id = ? AND kind = "
                + "'PLATE_FEE'", BigDecimal.class, sent.id())).isEqualByComparingTo("1800000");

        String typedSku = newDesign();
        UUID typedSet = liveSetOf(typedSku);
        Quotes.QuoteView typed = drafted(typedSku, List.of(new Quotes.Fee(FeeKind.PLATE_FEE, typedSku,
                new BigDecimal("2000000"))));
        plateSets.correctCost(typedSet, versionOf(typedSet), new BigDecimal("2500000"), "quote of the workshop",
                coordinator);
        Quotes.QuoteView waiting = sendable().send(sales, typed.id(), quotes.get(sales, typed.id()).version());
        assertThat(plateFeeOf(waiting.id())).as("what Sales typed is kept").isEqualByComparingTo("2000000");
        assertThat(waiting.status()).as("now below the floor: the Sales Manager decides").isEqualTo(QuoteStatus.DRAFT);
        assertThat(waiting.priceReviewPending()).isTrue();
    }

    @Test
    @DisplayName("9-#1: a revision printing on a base made again that nobody pays for charges both makings on one "
            + "fee line; the order records both, and the parent's next quote finds the base paid")
    void aRevisionChargesItsUnpaidBaseRemake() {
        CustomerSkuRows.Issued parent = sku(true);
        UUID base = liveSetOf(parent.sku());
        CustomerSkuRows.Issued revision = sku(false);
        UUID partial = tx.execute(s -> PlateSetRows.partial(jdbc, revision.id(), base));
        plateSets.retire(base, versionOf(base), PlateRetiredKind.WORN, "worn out", coordinator);
        UUID remade = plateSets.remake(base, versionOf(base), PlateSetCause.REMAKE_WORN, new BigDecimal("1000000"),
                false, null, null, null, coordinator).id();
        assertThat(jdbc.queryForObject("SELECT base_set_id FROM ordering.plate_set WHERE id = ?", UUID.class, partial))
                .as("the revision prints on the new base").isEqualTo(remade);

        Quotes.QuoteView draft = drafted(revision.sku(), List.of());
        assertThat(draft.fees()).singleElement().satisfies(fee ->
                assertThat(fee.amount()).as("its own plates and the base made again").isEqualByComparingTo("1600000"));
        UUID orderId = converted(accepted(draft));
        assertThat(jdbc.queryForList("""
                SELECT m.plate_set_id FROM ordering.quote_fee_line_making m
                  JOIN ordering.quote_fee_line f ON f.id = m.quote_fee_line_id
                 WHERE f.quote_id = ? ORDER BY m.seq""", UUID.class, draft.id())).containsExactly(partial, remade);
        assertThat(feeOrderOf(partial)).isEqualTo(orderId);
        assertThat(feeOrderOf(remade)).as("one making, one order").isEqualTo(orderId);

        Quotes.QuoteView parentQuote = drafted(parent.sku(), List.of());
        assertThat(parentQuote.fees()).isEmpty();
        assertThat(parentQuote.priceCheck().plateFees().getFirst().reason()).isEqualTo("FEE_CARRIED");
    }

    /**
     * A SKU whose kept set (made and paid for long ago, NONE) is in use until it is extended to {@code keptUntil}; its
     * last Vietnam day is the keep-until day. In the caller's transaction for the extension (its EXTENDED row with it).
     */
    private void keepUntil(UUID set, LocalDate keptUntil) {
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
                    VALUES (?, ?, 'EXTENDED', 'qa', ?, NOW())""", Identifiers.newId(), set, coordinator);
            jdbc.update("UPDATE ordering.plate_set SET extended_until = ? WHERE id = ?", keptUntil, set);
        });
    }

    @Test
    @DisplayName("A2 / SOAT-CODE-12 F3: the company bears expired plates only for the quote or order named, standing on "
            + "them by their keep-until day (inclusive) - never by a flag, never a quote sent the day after")
    void theCompanyBearsExpiredPlatesOnlyForTheQuoteNamed() {
        CustomerSkuRows.Issued issued = sku(false);
        UUID set = tx.execute(s -> PlateSetRows.usable(jdbc, issued.id(), LocalDate.now(VIETNAM).minusYears(5)));
        LocalDate sentOn = LocalDate.now(VIETNAM).minusDays(10);
        keepUntil(set, sentOn.plusDays(30));
        Quotes.QuoteView draft = drafted(issued.sku(), List.of());
        Quotes.QuoteView standing = sendable().send(sales, draft.id(), quotes.get(sales, draft.id()).version());
        assertThat(standing.status()).isEqualTo(QuoteStatus.SENT);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.quote SET sent_at = ? WHERE id = ?",
                sentOn.atTime(10, 0).atZone(VIETNAM).toInstant().atOffset(java.time.ZoneOffset.UTC), standing.id()));

        keepUntil(set, sentOn.minusDays(1));
        assertThatThrownBy(() -> plateSets.remake(set, versionOf(set), PlateSetCause.REMAKE_EXPIRED,
                new BigDecimal("1200000"), true, null, null, "agreed before they expired", coordinator))
                .as("naming nothing").extracting(PlateFeeMakingsIntegrationTest::code)
                .isEqualTo(ErrorCode.PLATE_SET_INVALID);
        assertThatThrownBy(() -> plateSets.remake(set, versionOf(set), PlateSetCause.REMAKE_EXPIRED,
                new BigDecimal("1200000"), true, standing.id(), null, "agreed before they expired", coordinator))
                .as("sent the day after the plates' last day").satisfies(e -> {
                    assertThat(code(e)).isEqualTo(ErrorCode.PLATE_SET_STATE_INVALID);
                    assertThat(((BusinessException) e).details().toString()).contains("NO_QUOTE_BEFORE_EXPIRY");
                });

        keepUntil(set, sentOn);
        PlateSetService.PlateSetView remade = plateSets.remake(set, versionOf(set), PlateSetCause.REMAKE_EXPIRED,
                new BigDecimal("1200000"), true, standing.id(), null, "agreed before they expired", coordinator);
        assertThat(remade.companyBorne()).isTrue();
        assertThat(remade.borneForQuoteId()).as("the quote it is borne for, stored").isEqualTo(standing.id());
        assertThat(remade.feeState()).isEqualTo(com.stockflow.order.internal.domain.PlateFeeState.BORNE);
        assertThat(drafted(issued.sku(), List.of()).priceCheck().plateFees().getFirst().reason())
                .isEqualTo("COMPANY_BORNE");
    }

    @Test
    @DisplayName("SOAT-CODE-12 F3: the order that pays for the plates' making never stands on their expiry; another "
            + "order not yet in production does")
    void theMakingsOwnOrderNeverQualifies() {
        CustomerSkuRows.Issued issued = sku(false);
        UUID set = tx.execute(s -> PlateSetRows.notMade(jdbc, issued.id()));
        UUID payer = converted(accepted(drafted(issued.sku(), List.of())));
        UUID other = converted(accepted(drafted(issued.sku(), List.of())));
        assertThat(feeOrderOf(set)).isEqualTo(payer);
        tx.executeWithoutResult(s -> PlateSetRows.made(jdbc, set, producer(), LocalDate.now(VIETNAM).minusYears(5)));
        keepUntil(set, LocalDate.now(VIETNAM).minusDays(1));
        tx.executeWithoutResult(s -> jdbc.update("""
                UPDATE ordering.quote SET sent_at = NOW() - INTERVAL '3 days' WHERE converted_order_id IN (?, ?)""",
                payer, other));

        assertThatThrownBy(() -> plateSets.remake(set, versionOf(set), PlateSetCause.REMAKE_EXPIRED,
                new BigDecimal("1200000"), true, null, payer, "agreed before they expired", coordinator))
                .satisfies(e -> assertThat(((BusinessException) e).details().toString())
                        .contains("NO_QUOTE_BEFORE_EXPIRY"));
        assertThat(plateSets.remake(set, versionOf(set), PlateSetCause.REMAKE_EXPIRED, new BigDecimal("1200000"),
                true, null, other, "agreed before they expired", coordinator).borneForOrderId()).isEqualTo(other);
    }

    @Test
    @DisplayName("SOAT-CODE-12 F6 (C5): an order whose plates' carrier was cancelled before the cancellation was "
            + "settled - its conversion gives the fee back under the plate locks and tells its Sales")
    void aConversionAfterTheCarrierWasCancelledTellsItsSales() {
        String sku = newDesign();
        UUID set = liveSetOf(sku);
        UUID carrying = converted(accepted(drafted(sku, List.of())));
        assertThat(feeOrderOf(set)).isEqualTo(carrying);
        Quotes.QuoteView second = accepted(drafted(sku, List.of()));
        assertThat(quotes.get(sales, second.id()).fees()).as("the making carried: no fee").isEmpty();
        // Cancelled with no event yet: the after-commit listener has not run.
        tx.executeWithoutResult(s -> jdbc.update("""
                UPDATE ordering.customer_order SET status = 'CANCELLED', cancellation_reason = 'test',
                       cancellation_reason_code = 'OTHER' WHERE id = ?""", carrying));

        UUID needing = converted(quotes.get(sales, second.id()));
        assertThat(feeOrderOf(set)).as("given back by the conversion").isNull();
        assertThat(jdbc.queryForObject("SELECT fee_state FROM ordering.plate_set WHERE id = ?", String.class, set))
                .isEqualTo("OWED");
        Await.until("the order printing with the owed making told", ASYNC, () -> jdbc.queryForObject("""
                SELECT count(*) FROM notification.user_notification WHERE dedupe_key = ?""", Integer.class,
                "plate-making-unpaid:" + set + ":" + needing + ":managers") > 0);
        assertThat(plateSets.releaseFees(carrying)).as("the listener, later, finds nothing to give back").isZero();
    }

    @Test
    @DisplayName("SOAT-CODE-12 F2: a supplement adding a SKU records every making its plate fee charges - the "
            + "revision's own plates and its base made again")
    void aSupplementRecordsEveryMakingItCharges() {
        CustomerSkuRows.Issued parent = sku(true);
        UUID base = liveSetOf(parent.sku());
        CustomerSkuRows.Issued revision = sku(false);
        UUID partial = tx.execute(s -> PlateSetRows.partial(jdbc, revision.id(), base));
        plateSets.retire(base, versionOf(base), PlateRetiredKind.WORN, "worn out", coordinator);
        UUID remade = plateSets.remake(base, versionOf(base), PlateSetCause.REMAKE_WORN, new BigDecimal("1000000"),
                false, null, null, null, coordinator).id();
        // An order of another SKU: the parent's own quote would charge the base made again.
        UUID orderId = converted(accepted(drafted(newDesign(), List.of())));

        Quotes.QuoteView opened = supplements.open(sales, quotes.get(sales, quoteOf(orderId)).id(), UUID.randomUUID(),
                null);
        Quotes.QuoteView edited = quotes.edit(sales, opened.id(), opened.version(), new Quotes.Draft(
                opened.validUntil(), opened.terms(), List.of(new Quotes.Line(revision.sku(), 3,
                List.of(new Quotes.Tier(2, new BigDecimal("3000"))), false, null, BigDecimal.ZERO, null, null)), null,
                List.of(), null, null, null, null, com.stockflow.support.DemoData.WAREHOUSE_HCM, List.of()));
        assertThat(edited.fees()).filteredOn(f -> revision.sku().equals(f.sku())).singleElement()
                .satisfies(f -> assertThat(f.amount()).isEqualByComparingTo("1600000"));
        accepted(edited);

        assertThat(feeOrderOf(partial)).isEqualTo(orderId);
        assertThat(feeOrderOf(remade)).as("the base's making recorded too").isEqualTo(orderId);
    }

    // ---- SOAT-CODE-13 N1 (QUYET-DINH-16-12 C6): a supplement taking a SKU off with its plate fee ----------------------

    /** A quote of two SKUs, three cartons each, with {@code fees}. */
    private Quotes.QuoteView draftedTwo(String first, String second, List<Quotes.Fee> fees) {
        return quotes.create(sales, QuoteProjects.create(jdbc, UUID.randomUUID(), customerId, new Quotes.Draft(
                Instant.now().plus(Duration.ofDays(7)), null, List.of(
                new Quotes.Line(first, 3, List.of(new Quotes.Tier(2, new BigDecimal("3000")))),
                new Quotes.Line(second, 3, List.of(new Quotes.Tier(2, new BigDecimal("3000"))))), null, fees)));
    }

    /** A SKU of the customer whose plates are made, paid for and usable: it never carries a plate fee. */
    private String usableSku() {
        CustomerSkuRows.Issued issued = sku(false);
        tx.executeWithoutResult(s -> PlateSetRows.usable(jdbc, issued.id()));
        return issued.sku();
    }

    private UUID lineOf(UUID orderId, String sku) {
        return jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ? AND sku = ?", UUID.class,
                orderId, sku);
    }

    /** The order's supplement, opened and drawn up: {@code lines} asked (changed or added), {@code removed} taken off. */
    private Quotes.QuoteView supplement(UUID orderId, List<Quotes.Line> lines, List<UUID> removed) {
        Quotes.QuoteView opened = supplements.open(sales, quoteOf(orderId), UUID.randomUUID(), null);
        return quotes.edit(sales, opened.id(), opened.version(), new Quotes.Draft(opened.validUntil(), opened.terms(),
                lines, null, List.of(), null, null, null, null, com.stockflow.support.DemoData.WAREHOUSE_HCM, removed));
    }

    private List<String> plateFeeSkusOf(UUID orderId) {
        return jdbc.queryForList("SELECT sku FROM ordering.order_fee_line WHERE order_id = ? AND kind = 'PLATE_FEE' "
                + "ORDER BY sku", String.class, orderId);
    }

    private String feeStateOf(UUID setId) {
        return jdbc.queryForObject("SELECT fee_state FROM ordering.plate_set WHERE id = ?", String.class, setId);
    }

    @Test
    @DisplayName("SOAT-CODE-13 N1: a supplement taking a SKU off before its plates are made gives the making back - "
            + "owed again, the order still printing with them told; a later supplement adding the SKU back charges it "
            + "once more")
    void aSupplementTakingASkuOffGivesItsMakingBack() {
        String taken = newDesign();
        UUID set = liveSetOf(taken);
        String stays = usableSku();
        UUID orderId = converted(accepted(draftedTwo(taken, stays, List.of())));
        assertThat(feeOrderOf(set)).isEqualTo(orderId);
        assertThat(plateFeeSkusOf(orderId)).containsExactly(taken);
        UUID stillPrinting = converted(accepted(drafted(taken, List.of())));

        Quotes.QuoteView off = supplement(orderId, List.of(), List.of(lineOf(orderId, taken)));
        assertThat(off.fees()).as("the fee goes with its SKU").noneMatch(f -> taken.equals(f.sku()));
        accepted(off);

        assertThat(plateFeeSkusOf(orderId)).isEmpty();
        assertThat(feeOrderOf(set)).as("given back").isNull();
        assertThat(feeStateOf(set)).isEqualTo("OWED");
        assertThat(jdbc.queryForList("SELECT action FROM ordering.plate_set_change WHERE plate_set_id = ? ORDER BY "
                + "changed_at, id", String.class, set)).endsWith("FEE_RECORDED", "FEE_RELEASED");
        Await.until("the order still printing with the plates told", ASYNC, () -> jdbc.queryForObject("""
                SELECT count(*) FROM notification.user_notification WHERE dedupe_key = ?""", Integer.class,
                "plate-making-unpaid:" + set + ":" + stillPrinting + ":managers") > 0);

        Quotes.QuoteView back = supplement(orderId, List.of(new Quotes.Line(taken, 3,
                List.of(new Quotes.Tier(2, new BigDecimal("3000"))), false, null, BigDecimal.ZERO, null, null)),
                List.of());
        assertThat(back.fees()).filteredOn(f -> taken.equals(f.sku())).as("owed again: charged on the SKU added back")
                .singleElement().satisfies(f -> assertThat(f.amount()).isEqualByComparingTo(KEPT_COST));
        accepted(back);
        assertThat(feeOrderOf(set)).as("carried again, once").isEqualTo(orderId);
        assertThat(plateFeeSkusOf(orderId)).containsExactly(taken);
    }

    @Test
    @DisplayName("SOAT-CODE-13 N1: once the plates were made for the order, a supplement cannot drop the fee line that "
            + "pays for them - refused when drawn up, and again when applied if they were made meanwhile")
    void aSupplementCannotDropTheFeeOfPlatesMadeForTheOrder() {
        String madeFirst = newDesign();
        UUID madeSet = liveSetOf(madeFirst);
        UUID madeOrder = converted(accepted(draftedTwo(madeFirst, usableSku(), List.of())));
        tx.executeWithoutResult(s -> PlateSetRows.made(jdbc, madeSet, producer(), LocalDate.now(VIETNAM)));
        assertThatThrownBy(() -> supplement(madeOrder, List.of(), List.of(lineOf(madeOrder, madeFirst))))
                .as("drawn up after the plates were made: refused at once").satisfies(e -> {
                    assertThat(code(e)).isEqualTo(ErrorCode.QUOTE_SUPPLEMENT_PLATES_MADE);
                    assertThat(((BusinessException) e).details()).containsEntry("sku", madeFirst);
                });

        String taken = newDesign();
        UUID set = liveSetOf(taken);
        UUID orderId = converted(accepted(draftedTwo(taken, usableSku(), List.of())));
        Quotes.QuoteView off = supplement(orderId, List.of(), List.of(lineOf(orderId, taken)));
        Quotes.QuoteView sent = sendable().send(sales, off.id(), quotes.get(sales, off.id()).version());
        tx.executeWithoutResult(s -> PlateSetRows.made(jdbc, set, producer(), LocalDate.now(VIETNAM)));

        assertThatThrownBy(() -> quotes.accept(portal, sent.id(), new Quotes.Acceptance(quotes.get(portal, sent.id())
                .version(), Map.of()))).as("made after the supplement was sent: applying it is refused")
                .extracting(PlateFeeMakingsIntegrationTest::code).isEqualTo(ErrorCode.QUOTE_SUPPLEMENT_PLATES_MADE);
        assertThat(feeOrderOf(set)).as("the order owes the making for good").isEqualTo(orderId);
        assertThat(plateFeeSkusOf(orderId)).containsExactly(taken);
    }

    @Test
    @DisplayName("SOAT-CODE-13 N1: a supplement taking off the SKU whose fee line pays for plates another SKU of the "
            + "order prints with too keeps the fee - the making stays carried, the line moved whole to that SKU")
    void aSharedSetKeepsItsFeeWhenOneSkuGoes() {
        String first = newDesign();
        UUID set = liveSetOf(first);
        CustomerSkuRows.Issued second = sku(false);
        tx.executeWithoutResult(s -> PlateSetRows.shareInstead(jdbc, set, second.id()));
        UUID orderId = converted(accepted(draftedTwo(first, second.sku(), List.of())));
        assertThat(feeOrderOf(set)).isEqualTo(orderId);
        List<String> feeSkus = plateFeeSkusOf(orderId);
        assertThat(feeSkus).as("one making, one fee line").hasSize(1);
        String charged = feeSkus.getFirst();
        String keeper = charged.equals(first) ? second.sku() : first;

        Quotes.QuoteView off = supplement(orderId, List.of(), List.of(lineOf(orderId, charged)));
        assertThat(off.fees()).as("the fee stays, on the SKU still printing with the plates")
                .filteredOn(f -> "PLATE_FEE".equals(f.kind().name())).singleElement()
                .satisfies(f -> {
                    assertThat(f.sku()).isEqualTo(keeper);
                    assertThat(f.amount()).isEqualByComparingTo(KEPT_COST);
                });
        accepted(off);

        assertThat(feeOrderOf(set)).as("still carried by the order printing with it").isEqualTo(orderId);
        assertThat(feeStateOf(set)).isEqualTo("CARRIED");
        assertThat(plateFeeSkusOf(orderId)).containsExactly(keeper);
    }

    // ---- SOAT-CODE-14 M1: a kept fee moves only to a SKU the order had; a SKU the supplement adds pays its own -------

    private static Quotes.Line added(String sku) {
        return new Quotes.Line(sku, 3, List.of(new Quotes.Tier(2, new BigDecimal("3000"))), false, null,
                BigDecimal.ZERO, null, null);
    }

    private List<UUID> makingsOf(UUID quoteId, String sku) {
        return jdbc.queryForList("""
                SELECT m.plate_set_id FROM ordering.quote_fee_line_making m
                  JOIN ordering.quote_fee_line f ON f.id = m.quote_fee_line_id
                 WHERE f.quote_id = ? AND f.sku = ? ORDER BY m.seq""", UUID.class, quoteId, sku);
    }

    @Test
    @DisplayName("SOAT-CODE-14 M1: a supplement swapping a SKU for one it adds that shares the plates gives the old fee "
            + "back and charges the added SKU on its own line - the supplement is sent, the making carried once")
    void aSkuAddedOnTheSameSetPaysItsOwnFee() {
        String taken = newDesign();
        UUID set = liveSetOf(taken);
        CustomerSkuRows.Issued sharing = sku(false);
        tx.executeWithoutResult(s -> PlateSetRows.shareInstead(jdbc, set, sharing.id()));
        UUID orderId = converted(accepted(draftedTwo(taken, usableSku(), List.of())));
        assertThat(feeOrderOf(set)).isEqualTo(orderId);
        assertThat(plateFeeSkusOf(orderId)).containsExactly(taken);

        Quotes.QuoteView swap = supplement(orderId, List.of(added(sharing.sku())), List.of(lineOf(orderId, taken)));
        assertThat(swap.fees()).filteredOn(f -> "PLATE_FEE".equals(f.kind().name())).as("the added SKU's own fee, as "
                + "the rule draws it on its line - the old one gone with its SKU").singleElement().satisfies(f -> {
                    assertThat(f.sku()).isEqualTo(sharing.sku());
                    assertThat(f.amount()).isEqualByComparingTo(KEPT_COST);
                });
        Quotes.QuoteView sent = sendable().send(sales, swap.id(), quotes.get(sales, swap.id()).version());
        assertThat(sent.status()).isEqualTo(QuoteStatus.SENT);
        assertThat(makingsOf(swap.id(), sharing.sku())).as("sent with the making it charges").containsExactly(set);
        quotes.accept(portal, sent.id(), new Quotes.Acceptance(quotes.get(portal, sent.id()).version(), Map.of()));

        assertThat(plateFeeSkusOf(orderId)).containsExactly(sharing.sku());
        assertThat(feeOrderOf(set)).as("charged again by the added SKU's fee: still the order's").isEqualTo(orderId);
        assertThat(feeStateOf(set)).isEqualTo("CARRIED");
    }

    @Test
    @DisplayName("SOAT-CODE-14 M1: a supplement swapping a SKU for a revision printing on its plates keeps Sales' own "
            + "fee line of the revision - its own plates and the base given back by the SKU taken off")
    void aRevisionAddedOnTheSetKeepsItsOwnFeeLine() {
        String taken = newDesign();
        UUID base = liveSetOf(taken);
        CustomerSkuRows.Issued revision = sku(false);
        UUID partial = tx.execute(s -> PlateSetRows.partial(jdbc, revision.id(), base));
        UUID orderId = converted(accepted(draftedTwo(taken, usableSku(), List.of())));
        assertThat(feeOrderOf(base)).isEqualTo(orderId);

        Quotes.QuoteView swap = supplement(orderId, List.of(added(revision.sku())), List.of(lineOf(orderId, taken)));
        assertThat(swap.fees()).filteredOn(f -> "PLATE_FEE".equals(f.kind().name())).singleElement().satisfies(f -> {
            assertThat(f.sku()).isEqualTo(revision.sku());
            assertThat(f.amount()).as("the revision's plates and its base, never the old fee added in")
                    .isEqualByComparingTo("2100000");
        });
        accepted(swap);
        assertThat(makingsOf(swap.id(), revision.sku())).containsExactly(partial, base);

        assertThat(plateFeeSkusOf(orderId)).containsExactly(revision.sku());
        assertThat(feeOrderOf(partial)).isEqualTo(orderId);
        assertThat(feeOrderOf(base)).as("one making, one fee: the revision's").isEqualTo(orderId);
    }

    private UUID quoteOf(UUID orderId) {
        return jdbc.queryForObject("SELECT id FROM ordering.quote WHERE converted_order_id = ? AND kind <> 'SUPPLEMENT' "
                + "ORDER BY created_at LIMIT 1", UUID.class, orderId);
    }
}
