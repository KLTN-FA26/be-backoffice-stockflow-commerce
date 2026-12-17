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
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.support.Await;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PlateSetRows;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.QuoteProjects;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SendableQuotes;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B2.5 (KE-HOACH 3.11.5, 3.11.6; BR-Q24) against the real database: the plate fee is charged once per making of a plate
 * set. Required and prefilled with the plates' cost for a making no order carries; refused, and removed without any
 * approval, for a usable set, a making another order carries or one the company bears; a send waits for the
 * coordinator when the plates must be made again at a cost nobody entered. Sent with what it is charged for (c.13);
 * below its floor it waits for the Sales Manager. The order the quote becomes carries the making
 * ({@code plate_set.fee_order_id}), so a second conversion is refused - also two at the same moment - and an order
 * cancelled before the plates were made gives the making back. Security is off here: the caller is passed in.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false"})
class QuotePlateFeeIntegrationTest {

    private static final Duration ASYNC = Duration.ofSeconds(20);
    /** The cost {@link PlateSetRows#notMade} gives a kept set. */
    private static final BigDecimal KEPT_COST = new BigDecimal("1500000");

    @Autowired Quotes quotes;
    @Autowired com.stockflow.order.api.QuoteMargins quoteMargins;
    @Autowired com.stockflow.order.internal.service.QuoteShippingFeeEstimateService freightBudgets;
    @Autowired CustomerService customers;
    @Autowired OrderService orders;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.stockflow.order.internal.service.PlateSetService plateSets;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;

    private CurrentUser sales;
    private CurrentUser manager;
    private CurrentUser portal;
    private UUID customerId;

    @BeforeEach
    void setUp() {
        sales = staff(Role.SALES_STAFF);
        manager = staff(Role.SALES_MANAGER);
        UUID portalUser = tx.execute(s -> ReferenceRows.user(entityManager));
        portal = new CurrentUser(portalUser, "portal-" + portalUser, Set.of(Role.CUSTOMER), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        customerId = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, phone, status, version, created_at)
                VALUES (?, ?, 'Cong ty Khuon', ?, '0901234567', 'ACTIVE', 0, NOW())""",
                customerId, portalUser, "plates-" + customerId + "@example.com"));
        customers.addAddress(customerId, sales.userId(), true, new SaveAddressCommand("SHIPPING", "Nguyen Van A",
                "0901234567", "1 Le Loi", null, "26734", "Ben Nghe", "79", "Ho Chi Minh", "VN", null, true, null));
    }

    private CurrentUser staff(Role role) {
        UUID id = tx.execute(s -> ReferenceRows.user(entityManager));
        return new CurrentUser(id, role.name().toLowerCase() + "-" + id, Set.of(role), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
    }

    /** A SKU never produced, its plates a kept FLEXO set not made yet, of {@link #KEPT_COST}. */
    private String newDesign() {
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 10, "STANDARD", false).sku();
        tx.executeWithoutResult(s -> PlateSetRows.notMade(jdbc, sku));
        return sku;
    }

    private UUID setOf(String sku) {
        return jdbc.queryForObject("""
                SELECT s.id FROM ordering.plate_set s JOIN ordering.plate_set_sku p ON p.plate_set_id = s.id
                 WHERE p.sku = ? AND s.status <> 'RETIRED'""", UUID.class, sku);
    }

    private UUID feeOrderOf(UUID setId) {
        return jdbc.queryForObject("SELECT fee_order_id FROM ordering.plate_set WHERE id = ?", UUID.class, setId);
    }

    /** 3 cartons of 10 at 3,000 VND a piece from 2 cartons, with {@code fees}. */
    private Quotes.Draft draft(String sku, List<Quotes.Fee> fees) {
        return new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null,
                List.of(new Quotes.Line(sku, 3, List.of(new Quotes.Tier(2, new BigDecimal("3000"))))), null, fees);
    }

    private Quotes.QuoteView drafted(String sku, List<Quotes.Fee> fees) {
        return quotes.create(sales, QuoteProjects.create(jdbc, UUID.randomUUID(), customerId, draft(sku, fees)));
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

    private SendableQuotes sendable() {
        return new SendableQuotes(quotes, freightBudgets, customers, jdbc, tx, entityManager);
    }

    @Test
    @DisplayName("A new design: the fee is required, prefilled with the plates' cost, sent with its charge; the order "
            + "carries the making, and the next quote of the SKU has none")
    void aFirstMakingIsChargedOnceOnItsOrder() {
        String sku = newDesign();
        UUID set = setOf(sku);
        Quotes.QuoteView draft = drafted(sku, List.of());
        assertThat(draft.fees()).singleElement().satisfies(fee -> {
            assertThat(fee.kind()).isEqualTo(FeeKind.PLATE_FEE);
            assertThat(fee.amount()).as("prefilled with the floor").isEqualByComparingTo(KEPT_COST);
        });
        Quotes.PlateFeeCheck check = draft.priceCheck().plateFees().getFirst();
        assertThat(check.decision()).isEqualTo("REQUIRED");
        assertThat(check.reason()).isEqualTo("FIRST_MAKING");
        assertThat(check.floorAmount()).isEqualByComparingTo(KEPT_COST);
        assertThat(check.plateStatus()).isEqualTo("NOT_MADE");
        assertThat(check.needsApproval()).isFalse();

        Quotes.QuoteView accepted = accepted(draft);
        Map<String, Object> charge = jdbc.queryForMap("""
                SELECT plate_set_id, plate_cause, plate_cost, plate_floor, price_zone FROM ordering.quote_fee_line
                 WHERE quote_id = ? AND kind = 'PLATE_FEE'""", accepted.id());
        assertThat(charge.get("plate_set_id")).as("c.13: what it is charged for, taken at sending").isEqualTo(set);
        assertThat(charge.get("plate_cause")).isEqualTo("NEW_DESIGN");
        assertThat((BigDecimal) charge.get("plate_cost")).isEqualByComparingTo(KEPT_COST);
        assertThat((BigDecimal) charge.get("plate_floor")).isEqualByComparingTo(KEPT_COST);
        assertThat(charge.get("price_zone")).isEqualTo("AT_OR_ABOVE_SUGGESTED");
        assertThat(quotes.get(sales, accepted.id()).priceCheck().snapshot()).isTrue();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.quote_fee_line SET "
                + "amount = 1, price_zone = 'BELOW_FLOOR' WHERE quote_id = ? AND kind = 'PLATE_FEE'", accepted.id())))
                .hasMessageContaining("kept as sent");

        UUID orderId = converted(accepted);
        assertThat(feeOrderOf(set)).as("the order carries the making").isEqualTo(orderId);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.plate_set_change WHERE plate_set_id = ? "
                + "AND action = 'FEE_RECORDED' AND changed_by = ?", Integer.class, set, sales.userId())).isEqualTo(1);

        Quotes.QuoteView next = drafted(sku, List.of());
        assertThat(next.fees()).as("charged once: the next quote has none").isEmpty();
        assertThat(next.priceCheck().plateFees().getFirst().reason()).isEqualTo("FEE_CARRIED");
        assertThatThrownBy(() -> drafted(sku, List.of(new Quotes.Fee(FeeKind.PLATE_FEE, sku, KEPT_COST))))
                .as("a typed fee for a making carried is refused").extracting(QuotePlateFeeIntegrationTest::code)
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    @DisplayName("Two drafts of a new SKU: once one becomes an order, the other's fee is refused and removed without "
            + "approval")
    void theOtherDraftDropsItsFeeWithoutApproval() {
        String sku = newDesign();
        Quotes.QuoteView first = drafted(sku, List.of());
        Quotes.QuoteView second = drafted(sku, List.of());
        assertThat(second.fees()).as("both carry it while no order does").hasSize(1);
        converted(accepted(first));

        assertThatThrownBy(() -> sendable().send(sales, second.id(), second.version()))
                .extracting(QuotePlateFeeIntegrationTest::code).isEqualTo(ErrorCode.QUOTE_PLATE_FEE_REORDER);
        Quotes.QuoteView edited = quotes.edit(sales, second.id(), second.version(), draft(sku, List.of()));
        assertThat(edited.fees()).isEmpty();
        Quotes.QuoteView sent = sendable().send(sales, second.id(), edited.version());
        assertThat(sent.status()).as("no price review: dropping a fee charged elsewhere is not a price below its "
                + "floor").isEqualTo(QuoteStatus.SENT);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.quote_price_review WHERE quote_id = ?",
                Integer.class, second.id())).isZero();
    }

    @Test
    @DisplayName("Two quotes charging one making, converted at the same moment: exactly one order carries it, the "
            + "other conversion is refused, nobody deadlocks")
    void twoConversionsAtOnceChargeTheMakingOnce() throws Exception {
        String sku = newDesign();
        UUID set = setOf(sku);
        Quotes.QuoteView a = accepted(drafted(sku, List.of()));
        Quotes.QuoteView b = accepted(drafted(sku, List.of()));

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<Object>> results = new ArrayList<>();
        for (Quotes.QuoteView quote : List.of(a, b)) {
            Callable<Object> conversion = () -> {
                start.await();
                try {
                    return converted(quote);
                } catch (BusinessException refused) {
                    return refused.errorCode();
                }
            };
            results.add(pool.submit(conversion));
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).as("no deadlock").isTrue();
        List<Object> outcomes = new ArrayList<>();
        for (Future<Object> result : results) {
            outcomes.add(result.get());
        }

        assertThat(outcomes).filteredOn(UUID.class::isInstance).as("exactly one order").hasSize(1);
        assertThat(outcomes).filteredOn(ErrorCode.class::isInstance).containsExactly(ErrorCode.QUOTE_PLATE_FEE_REORDER);
        UUID winner = (UUID) outcomes.stream().filter(UUID.class::isInstance).findFirst().orElseThrow();
        assertThat(feeOrderOf(set)).isEqualTo(winner);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.quote WHERE id IN (?, ?) AND status = "
                + "'CONVERTED'", Integer.class, a.id(), b.id())).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM ordering.customer_order o
                 WHERE o.customer_id = ? AND o.status <> 'CANCELLED'""", Integer.class, customerId))
                .as("the refused conversion left no order behind").isEqualTo(1);
    }

    @Test
    @DisplayName("Waived below the plates' cost: it waits for the Sales Manager, who sees the fee against the cost")
    void aWaiverWaitsForTheSalesManager() {
        String sku = newDesign();
        Quotes.QuoteView draft = drafted(sku, List.of(new Quotes.Fee(FeeKind.PLATE_FEE, sku, BigDecimal.ZERO)));
        assertThat(draft.priceCheck().needsApproval()).isTrue();
        assertThat(draft.priceCheck().plateFees().getFirst().verdict()).isEqualTo("BELOW_FLOOR");

        Quotes.QuoteView waiting = sendable().send(sales, draft.id(), draft.version());
        assertThat(waiting.status()).isEqualTo(QuoteStatus.DRAFT);
        assertThat(waiting.priceReviewPending()).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM ordering.quote_price_review_line l JOIN ordering.quote_price_review r
                    ON r.id = l.review_id
                 WHERE r.quote_id = ? AND l.kind = 'PLATE_FEE' AND l.price_zone = 'BELOW_FLOOR' AND l.unit_cost = ?""",
                Integer.class, waiting.id(), KEPT_COST)).isEqualTo(1);
        Quotes.PriceReviewMargins margins = quotes.priceReviewMargins(manager, waiting.id());
        assertThat(margins.plateFees()).singleElement().satisfies(fee -> {
            assertThat(fee.plateCost()).isEqualByComparingTo(KEPT_COST);
            assertThat(fee.price()).isEqualByComparingTo(BigDecimal.ZERO);
            assertThat(fee.zone()).isEqualTo("BELOW_FLOOR");
            assertThat(fee.makings()).as("SOAT-CODE-13 N3: the makings it charges now").singleElement()
                    .satisfies(m -> assertThat(m.cost()).isEqualByComparingTo(KEPT_COST));
            assertThat(fee.makingsChanged()).as("as submitted").isFalse();
        });
        assertThat(margins.belowCost()).as("SOAT-CODE-13 Q5: a plate fee under its cost is below cost").isTrue();
        assertThatThrownBy(() -> quotes.approvePrice(manager, waiting.id(), waiting.version(), null, false))
                .as("Q5: approved only with the reason written down")
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.QUOTE_BELOW_COST_REASON_REQUIRED));

        Quotes.QuoteView approved = quotes.approvePrice(manager, waiting.id(), waiting.version(),
                "A large customer: the company bears the first plates", false);
        assertThat(approved.status()).isEqualTo(QuoteStatus.SENT);
        assertThat(jdbc.queryForObject("SELECT price_zone FROM ordering.quote_fee_line WHERE quote_id = ? AND kind = "
                + "'PLATE_FEE'", String.class, approved.id())).isEqualTo("BELOW_FLOOR");

        // SOAT-CODE-14 M4: the margin report counts the plate fee approved below the plates' cost as below cost.
        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
        List<com.stockflow.order.api.QuoteMargins.Row> belowCost = quoteMargins.all(new com.stockflow.order.api.QuoteMargins
                .Filter(com.stockflow.order.api.QuoteMargins.Basis.QUOTES, today, today, null, customerId, null, null,
                true), 100);
        assertThat(belowCost).as("the 'below cost only' filter keeps it").singleElement().satisfies(row -> {
            assertThat(row.quoteId()).isEqualTo(approved.id());
            assertThat(row.belowCost()).isTrue();
            assertThat(row.lines()).as("no goods break below cost")
                    .allSatisfy(l -> assertThat(l.tiers()).noneMatch(t -> t.zone()
                            == com.stockflow.order.api.QuoteMargins.Zone.BELOW_COST));
        });
    }

    /** A draft of SKUs {@code waived} (its plate fee typed at 0, below the cost) and {@code prefilled} (left as offered). */
    private Quotes.QuoteView waitingWith(String waived, String prefilled) {
        List<Quotes.Tier> tiers = List.of(new Quotes.Tier(2, new BigDecimal("3000")));
        Quotes.QuoteView draft = quotes.create(sales, QuoteProjects.create(jdbc, UUID.randomUUID(), customerId,
                new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null,
                        List.of(new Quotes.Line(waived, 3, tiers), new Quotes.Line(prefilled, 3, tiers)), null,
                        List.of(new Quotes.Fee(FeeKind.PLATE_FEE, waived, BigDecimal.ZERO)))));
        assertThat(draft.fees()).extracting(Quotes.FeeView::sku).containsExactlyInAnyOrder(waived, prefilled);
        Quotes.QuoteView waiting = sendable().send(sales, draft.id(), draft.version());
        assertThat(waiting.priceReviewPending()).isTrue();
        return waiting;
    }

    @Test
    @DisplayName("SOAT-CODE-12 F4: the coordinator corrects a cost while the quote waits - at the approval the "
            + "prefilled fee follows it, the waived one is approved as it is, the makings written as approved")
    void aPrefilledFeeFollowsTheMakingsAtTheApproval() {
        String waived = newDesign();
        String prefilled = newDesign();
        Quotes.QuoteView waiting = waitingWith(waived, prefilled);
        UUID set = setOf(prefilled);
        plateSets.correctCost(set, jdbc.queryForObject("SELECT version FROM ordering.plate_set WHERE id = ?",
                Long.class, set), new BigDecimal("1800000"), "quote of the workshop", manager.userId());

        Quotes.QuoteView approved = quotes.approvePrice(manager, waiting.id(), quotes.get(manager, waiting.id())
                .version(), "A large customer", false);
        assertThat(approved.status()).isEqualTo(QuoteStatus.SENT);
        assertThat(approved.fees()).filteredOn(f -> prefilled.equals(f.sku())).singleElement()
                .satisfies(f -> assertThat(f.amount()).isEqualByComparingTo("1800000"));
        assertThat(jdbc.queryForObject("""
                SELECT m.plate_cost FROM ordering.quote_fee_line_making m JOIN ordering.quote_fee_line f
                    ON f.id = m.quote_fee_line_id WHERE f.quote_id = ? AND f.sku = ?""", BigDecimal.class,
                approved.id(), prefilled)).as("the making row flushed at the approval").isEqualByComparingTo("1800000");
    }

    @Test
    @DisplayName("SOAT-CODE-12 F4: another order carries a prefilled fee's making while the quote waits - not approved, "
            + "the manager is told to return the quote")
    void aPrefilledFeeWithNoMakingLeftIsNotApproved() {
        String waived = newDesign();
        String prefilled = newDesign();
        Quotes.QuoteView waiting = waitingWith(waived, prefilled);
        converted(accepted(drafted(prefilled, List.of())));
        assertThatThrownBy(() -> quotes.approvePrice(manager, waiting.id(), quotes.get(manager, waiting.id())
                .version(), null, false)).satisfies(e -> {
                    assertThat(code(e)).isEqualTo(ErrorCode.QUOTE_PLATE_FEE_REORDER);
                    assertThat(((BusinessException) e).messageKey()).isEqualTo("refusal.quote.plateFeeNoMakingLeft");
                });
    }

    @Test
    @DisplayName("SOAT-CODE-12 F4: a plate fee Sales typed whose making another order carries now cannot be approved - "
            + "the manager is told to return the quote")
    void aTypedFeeWithNoMakingLeftIsNotApproved() {
        String waived = newDesign();
        String prefilled = newDesign();
        Quotes.QuoteView waiting = waitingWith(waived, prefilled);
        converted(accepted(drafted(waived, List.of())));

        assertThatThrownBy(() -> quotes.approvePrice(manager, waiting.id(), quotes.get(manager, waiting.id())
                .version(), null, false)).satisfies(e -> {
                    assertThat(code(e)).isEqualTo(ErrorCode.QUOTE_PLATE_FEE_REORDER);
                    assertThat(((BusinessException) e).messageKey()).isEqualTo("refusal.quote.plateFeeNoMakingLeft");
                    assertThat(((BusinessException) e).details().toString()).contains("FEE_CARRIED");
                });
        assertThat(quotes.get(sales, waiting.id()).status()).as("still waiting, for Sales to change it")
                .isEqualTo(QuoteStatus.DRAFT);
    }

    @Test
    @DisplayName("Plates worn out and not made again: the quote waits for the coordinator's remake cost; with it, the "
            + "customer's remake is required at that cost")
    void aRemakeWaitsForItsCost() {
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 10, "STANDARD", true).sku();
        UUID worn = setOf(sku);
        Quotes.QuoteView draft = drafted(sku, List.of());
        assertThat(draft.fees()).as("usable plates: no fee").isEmpty();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
                    VALUES (gen_random_uuid(), ?, 'RETIRED', 'worn out', ?, NOW())""", worn, sales.userId());
            jdbc.update("UPDATE ordering.plate_set SET status = 'RETIRED', retired_kind = 'WORN', retired_reason = "
                    + "'worn out', retired_by = ?, retired_at = NOW() WHERE id = ?", sales.userId(), worn);
        });

        assertThatThrownBy(() -> sendable().send(sales, draft.id(), draft.version())).satisfies(e -> {
            assertThat(code(e)).isEqualTo(ErrorCode.QUOTE_PRICING_NOT_READY);
            assertThat(((BusinessException) e).details().toString()).contains("PLATE_REMAKE_COST_MISSING");
        });

        UUID remake = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause,
                                                    company_borne, based_on_set_id, status, entered_by, entered_at)
                    VALUES (?, 'FLEXO', 'REUSABLE', 4, 900000, 'REMAKE_WORN', FALSE, ?, 'NOT_MADE', ?, NOW())""",
                    remake, worn, sales.userId());
            jdbc.update("INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku) SELECT ?, c.id, c.sku "
                    + "FROM product.customer_skus c WHERE c.sku = ?", remake, sku);
            jdbc.update("""
                    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_after, changed_by, changed_at)
                    VALUES (gen_random_uuid(), ?, 'CREATED', 900000, ?, NOW())""", remake, sales.userId());
        });
        assertThatThrownBy(() -> sendable().send(sales, draft.id(), draft.version()))
                .extracting(QuotePlateFeeIntegrationTest::code).isEqualTo(ErrorCode.QUOTE_PLATE_FEE_MISSING);
        Quotes.QuoteView edited = quotes.edit(sales, draft.id(), draft.version(), draft(sku, List.of()));
        assertThat(edited.fees()).singleElement().satisfies(fee ->
                assertThat(fee.amount()).as("the customer pays the remake").isEqualByComparingTo("900000"));
        assertThat(edited.priceCheck().plateFees().getFirst().reason()).isEqualTo("REMAKE");
        Quotes.QuoteView accepted = accepted(edited);
        assertThat(feeOrderOf(remake)).isNull();
        UUID orderId = converted(accepted);
        assertThat(feeOrderOf(remake)).isEqualTo(orderId);
    }

    @Test
    @DisplayName("Plates the workshop damaged: the company bears the making - no fee line, and the quote is sent")
    void theWorkshopsDamageIsTheCompanys() {
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 10, "STANDARD", true).sku();
        UUID damaged = setOf(sku);
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
                    VALUES (gen_random_uuid(), ?, 'RETIRED', 'cracked in the workshop', ?, NOW())""", damaged,
                    sales.userId());
            jdbc.update("UPDATE ordering.plate_set SET status = 'RETIRED', retired_kind = "
                    + "'DAMAGED_OR_LOST_BY_WORKSHOP', retired_reason = 'cracked in the workshop', retired_by = ?, "
                    + "retired_at = NOW() WHERE id = ?", sales.userId(), damaged);
        });
        assertThatThrownBy(() -> drafted(sku, List.of(new Quotes.Fee(FeeKind.PLATE_FEE, sku, KEPT_COST))))
                .extracting(QuotePlateFeeIntegrationTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        Quotes.QuoteView draft = drafted(sku, List.of());
        assertThat(draft.fees()).isEmpty();
        assertThat(draft.priceCheck().plateFees().getFirst().reason()).isEqualTo("COMPANY_BORNE");
        assertThat(sendable().send(sales, draft.id(), draft.version()).status()).isEqualTo(QuoteStatus.SENT);
    }

    @Test
    @DisplayName("The order carrying the fee cancelled before the plates were made: the making is charged again")
    void aCancelledOrderGivesTheMakingBack() {
        String sku = newDesign();
        UUID set = setOf(sku);
        UUID orderId = converted(accepted(drafted(sku, List.of())));
        assertThat(feeOrderOf(set)).isEqualTo(orderId);

        com.stockflow.support.WithCurrentUser.run(sales, DataScope.ALL,
                () -> orders.cancel(orderId, "customer changed their mind"));
        Await.until("the making given back", ASYNC, () -> feeOrderOf(set) == null);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.plate_set_change WHERE plate_set_id = ? "
                + "AND action = 'FEE_RELEASED'", Integer.class, set)).isEqualTo(1);
        Quotes.QuoteView again = drafted(sku, List.of());
        assertThat(again.fees()).as("required again").singleElement()
                .satisfies(fee -> assertThat(fee.amount()).isEqualByComparingTo(KEPT_COST));
        UUID nextOrder = converted(accepted(again));
        assertThat(feeOrderOf(set)).isEqualTo(nextOrder);
    }

    @Test
    @DisplayName("SOAT-CODE-14 M3: the order carrying the fee cancelled once the plates were made, keeping none of its "
            + "money (nothing was collected): the company bears the making, and the next quote charges nothing")
    void aCancelledOrderKeepingNothingLeavesAMakingAlreadyMadeToTheCompany() {
        String sku = newDesign();
        UUID set = setOf(sku);
        UUID orderId = converted(accepted(drafted(sku, List.of())));
        UUID producer = jdbc.queryForObject("SELECT id FROM ordering.producer WHERE status = 'ACTIVE' ORDER BY code, "
                + "id LIMIT 1", UUID.class);
        tx.executeWithoutResult(s -> PlateSetRows.made(jdbc, set, producer, LocalDate.now(ZoneId.of(
                "Asia/Ho_Chi_Minh"))));

        com.stockflow.support.WithCurrentUser.run(sales, DataScope.ALL,
                () -> orders.cancel(orderId, "customer changed their mind"));
        Await.until("the cancellation heard", ASYNC, () -> Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM event_publication WHERE listener_id LIKE '%PlateFeeReleaseListener%'
                                  AND serialized_event LIKE ? AND completion_date IS NOT NULL)""", Boolean.class,
                "%" + orderId + "%")));
        assertThat(feeOrderOf(set)).as("no order pays for it any more").isNull();
        assertThat(jdbc.queryForObject("SELECT fee_state FROM ordering.plate_set WHERE id = ?", String.class, set))
                .isEqualTo("BORNE");
        Quotes.QuoteView next = drafted(sku, List.of());
        assertThat(next.fees()).as("a usable set the company bears: no fee").isEmpty();
        assertThat(next.priceCheck().plateFees().getFirst().reason()).isEqualTo("USABLE_SET");
    }
}
