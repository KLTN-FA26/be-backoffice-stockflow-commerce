package com.stockflow.order;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.error.NotFoundException;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.contracts.CostSheetPublished;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.MarginPolicyService;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.support.Await;
import com.stockflow.support.CostSheetRows;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B2.3 (ADR-0021; KE-HOACH 3.5 - 3.10; BR-Q10 - BR-Q16), against a real PostgreSQL with every migration: a quote whose
 * price breaks are measured against their cost and margin band when it is sent.
 *
 * <p>What is pinned: at or above the floor it is sent at once and every break keeps the band it was sent with; below
 * the floor - or the cost - it waits, a DRAFT the customer never sees, locked until another person approves it (below
 * cost only with a reason), rejects it or Sales withdraw it; a break with no cost refuses the send naming it; "approve
 * and keep as the SKU's band" writes the band in the approval's transaction and rolls back with it; a policy change
 * moves drafts at once and never a quote sent; a cost published prices the drafts' unpriced lines. Security is off in
 * this context: the caller is passed in, as the controller does; who holds the approval is pinned by
 * {@code PermissionMatrixTest}.</p>
 *
 * <p>Each test issues its own SKU with a cost of {@value #COST} a unit from 1 carton; its floor and suggested price are
 * read from the quote's own price check, so the SKU's print product type, whatever pair it has, does not matter.</p>
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false"})
class QuotePriceApprovalIntegrationTest {

    private static final int PER_CARTON = 10;
    private static final long COST = 1_000;

    @Autowired Quotes quotes;
    @Autowired com.stockflow.order.internal.service.QuoteShippingFeeEstimateService freightBudgets;
    @Autowired com.stockflow.customer.api.CustomerService freightCustomers;
    @Autowired MarginPolicyService marginPolicies;
    @Autowired ApplicationEventPublisher events;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;

    private CurrentUser sales;
    private CurrentUser manager;
    private CurrentUser portal;
    private UUID customerId;
    private String sku;
    private UUID sheetId;
    private BigDecimal floor;
    private BigDecimal suggested;

    @BeforeEach
    void setUp() {
        sales = staff(Role.SALES_STAFF);
        manager = staff(Role.SALES_MANAGER);
        UUID portalUser = tx.execute(s -> ReferenceRows.user(entityManager));
        customerId = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, phone, status, version, created_at)
                VALUES (?, ?, 'Cong ty In Ly B', ?, '0901234567', 'ACTIVE', 0, NOW())""",
                customerId, portalUser, "buyer-" + customerId + "@example.com"));
        portal = new CurrentUser(portalUser, "portal-" + portalUser, Set.of(Role.CUSTOMER), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, PER_CARTON).sku();
        sheetId = CostSheetRows.cover(jdbc, tx, entityManager, sku, COST);
        Quotes.PriceCheckTier band = drafted(COST).priceCheck().lines().getFirst().tiers().getFirst();
        floor = band.floorUnitPrice();
        suggested = band.suggestedUnitPrice();
        assertThat(floor).as("a floor above the cost").isGreaterThan(BigDecimal.valueOf(COST));
    }

    private CurrentUser staff(Role role) {
        UUID id = tx.execute(s -> ReferenceRows.user(entityManager));
        return new CurrentUser(id, role.name().toLowerCase() + "-" + id, Set.of(role), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
    }

    private Quotes.QuoteView drafted(long unitPrice) {
        return drafted(BigDecimal.valueOf(unitPrice));
    }

    private Quotes.QuoteView drafted(BigDecimal unitPrice) {
        return quotes.create(sales, com.stockflow.support.QuoteProjects.create(jdbc, UUID.randomUUID(), customerId,
                new Quotes.Draft(Instant.now().plus(7, ChronoUnit.DAYS), null,
                        List.of(new Quotes.Line(sku, 3, List.of(new Quotes.Tier(1, unitPrice)))))));
    }

    private Quotes.QuoteView sent(Quotes.QuoteView quote) {
        return sendable().send(sales, quote.id(), quote.version());
    }

    private String reviewOutcome(UUID quoteId) {
        return jdbc.queryForObject("SELECT outcome FROM ordering.quote_price_review WHERE quote_id = ? "
                + "ORDER BY submitted_at DESC LIMIT 1", String.class, quoteId);
    }

    private Map<String, Object> tierRow(UUID quoteId) {
        return jdbc.queryForMap("""
                SELECT t.price_zone, t.cost_sheet_id, t.cost_break_cartons, t.unit_cost, t.floor_unit_price,
                       t.suggested_unit_price, t.band_snapshot_at
                  FROM ordering.quote_price_tier t JOIN ordering.quote_line l ON l.id = t.quote_line_id
                 WHERE l.quote_id = ?""", quoteId);
    }

    private static ErrorCode code(Throwable e) {
        return ((BusinessException) e).errorCode();
    }

    @Test
    @DisplayName("At or above the floor it is sent at once, every break keeping its band and zone")
    void sentDirectlyWithItsBand() {
        Quotes.QuoteView atSuggested = sent(drafted(suggested));
        Quotes.QuoteView atFloor = sent(drafted(floor));

        assertThat(atSuggested.status()).isEqualTo(QuoteStatus.SENT);
        assertThat(atFloor.status()).isEqualTo(QuoteStatus.SENT);
        Map<String, Object> row = tierRow(atSuggested.id());
        assertThat(row.get("price_zone")).isEqualTo("AT_OR_ABOVE_SUGGESTED");
        assertThat(row.get("cost_sheet_id")).isEqualTo(sheetId);
        assertThat(row.get("cost_break_cartons")).isEqualTo(1);
        assertThat((BigDecimal) row.get("unit_cost")).isEqualByComparingTo(BigDecimal.valueOf(COST));
        assertThat(row.get("band_snapshot_at")).isNotNull();
        assertThat(tierRow(atFloor.id()).get("price_zone")).isEqualTo("DISCRETION");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.quote_price_review WHERE quote_id IN (?, ?)",
                Integer.class, atSuggested.id(), atFloor.id())).isZero();
        Quotes.PriceCheckView shown = quotes.get(sales, atFloor.id()).priceCheck();
        assertThat(shown.snapshot()).as("read from the band it was sent with").isTrue();
        assertThat(shown.lines().getFirst().tiers().getFirst().verdict()).isEqualTo("DISCRETION");
    }

    @Test
    @DisplayName("Below the floor it waits hidden and locked until another person approves it")
    void belowTheFloorWaitsForTheSalesManager() {
        Quotes.QuoteView drafted = drafted(floor.subtract(BigDecimal.ONE));
        assertThat(drafted.priceCheck().needsApproval()).isTrue();
        assertThat(drafted.priceCheck().snapshot()).isFalse();
        assertThat(drafted.priceCheck().lines().getFirst().tiers().getFirst().verdict()).isEqualTo("BELOW_FLOOR");

        Quotes.QuoteView waiting = sent(drafted);

        assertThat(waiting.status()).isEqualTo(QuoteStatus.DRAFT);
        assertThat(waiting.priceReviewPending()).isTrue();
        assertThat(waiting.priceReview().outcome()).isEqualTo("PENDING");
        assertThat(waiting.priceReview().dueAt()).isAfter(waiting.priceReview().submittedAt());
        assertThat(waiting.priceReview().lines().getFirst().tiers().getFirst().verdict()).isEqualTo("BELOW_FLOOR");
        assertThat(tierRow(waiting.id()).get("price_zone")).isEqualTo("BELOW_FLOOR");
        assertThat(jdbc.queryForObject("SELECT below_cost FROM ordering.quote_price_review WHERE quote_id = ?",
                Boolean.class, waiting.id())).isFalse();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM ordering.quote_price_review_line l JOIN ordering.quote_price_review r
                    ON r.id = l.review_id WHERE r.quote_id = ? AND l.price_zone = 'BELOW_FLOOR' AND l.cost_sheet_id = ?""",
                Integer.class, waiting.id(), sheetId)).isEqualTo(1);
        // The customer never sees a draft: not this one either.
        assertThatThrownBy(() -> quotes.get(portal, waiting.id())).isInstanceOf(NotFoundException.class);
        // The Sales Manager's queue lists it.
        assertThat(quotes.list(manager, new Quotes.Criteria(customerId, null, null, 0, 20, null, true)).items())
                .extracting(Quotes.Row::id).containsExactly(waiting.id());
        // Locked: not edited while it waits.
        assertThatThrownBy(() -> quotes.edit(sales, waiting.id(), waiting.version(), new Quotes.Draft(
                Instant.now().plus(7, ChronoUnit.DAYS), null,
                List.of(new Quotes.Line(sku, 3, List.of(new Quotes.Tier(1, suggested)))))))
                .extracting(QuotePriceApprovalIntegrationTest::code).isEqualTo(ErrorCode.QUOTE_PRICE_REVIEW_PENDING);
        // Whoever asked does not decide.
        assertThatThrownBy(() -> quotes.approvePrice(sales, waiting.id(), waiting.version(), null, false, null))
                .extracting(QuotePriceApprovalIntegrationTest::code).isEqualTo(ErrorCode.QUOTE_PRICE_REVIEW_SELF);
        // The Manager reads the cost and the margins; Sales never do.
        Quotes.PriceReviewMargins margins = quotes.priceReviewMargins(manager, waiting.id());
        assertThat(margins.belowCost()).isFalse();
        assertThat(margins.lines().getFirst().unitCost()).isEqualByComparingTo(BigDecimal.valueOf(COST));
        assertThat(margins.lines().getFirst().zone()).isEqualTo("BELOW_FLOOR");
        assertThat(margins.lines().getFirst().floorNow()).isEqualByComparingTo(floor);

        Quotes.QuoteView approved = quotes.approvePrice(manager, waiting.id(), waiting.version(), "Khach lon", false, null);

        assertThat(approved.status()).isEqualTo(QuoteStatus.SENT);
        assertThat(approved.sentBy()).isEqualTo(sales.userId());
        assertThat(approved.priceReview().outcome()).isEqualTo("APPROVED");
        assertThat(approved.priceReview().reason()).as("a note not shown to Sales").isNull();
        assertThat(quotes.get(portal, approved.id()).status()).isEqualTo(QuoteStatus.SENT);
    }

    @Test
    @DisplayName("Below cost: Sales read BELOW_FLOOR; approved only with a reason, never as the SKU's band")
    void belowCostNeedsAReason() {
        Quotes.QuoteView waiting = sent(drafted(COST - 1));

        assertThat(waiting.priceReviewPending()).isTrue();
        assertThat(waiting.priceCheck().lines().getFirst().tiers().getFirst().verdict()).isEqualTo("BELOW_FLOOR");
        assertThat(waiting.priceReview().lines().getFirst().tiers().getFirst().verdict()).isEqualTo("BELOW_FLOOR");
        assertThat(tierRow(waiting.id()).get("price_zone")).isEqualTo("BELOW_COST");
        assertThat(quotes.priceReviewMargins(manager, waiting.id()).belowCost()).isTrue();

        assertThatThrownBy(() -> quotes.approvePrice(manager, waiting.id(), waiting.version(), " ", false, null))
                .extracting(QuotePriceApprovalIntegrationTest::code)
                .isEqualTo(ErrorCode.QUOTE_BELOW_COST_REASON_REQUIRED);
        assertThatThrownBy(() -> quotes.approvePrice(manager, waiting.id(), waiting.version(), "Thanh ly",
                false, new Quotes.SetSkuBand(null)))
                .extracting(QuotePriceApprovalIntegrationTest::code).isEqualTo(ErrorCode.PRICE_APPROVAL_BAND_NOT_ALLOWED);
        assertThat(reviewOutcome(waiting.id())).as("the refusal rolled the approval back").isEqualTo("PENDING");

        Quotes.QuoteView approved = quotes.approvePrice(manager, waiting.id(), waiting.version(), "Thanh ly hang ton",
                true, null);

        assertThat(approved.status()).isEqualTo(QuoteStatus.SENT);
        assertThat(approved.priceReview().reason()).as("shown to Sales").isEqualTo("Thanh ly hang ton");
    }

    @Test
    @DisplayName("A break with no cost: the draft saves, the send answers 409 naming the line and why")
    void noCostRefusesTheSend() {
        String bare = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, PER_CARTON).sku();
        Quotes.QuoteView draft = quotes.create(sales, com.stockflow.support.QuoteProjects.create(jdbc,
                UUID.randomUUID(), customerId, new Quotes.Draft(Instant.now().plus(7, ChronoUnit.DAYS), null,
                        List.of(new Quotes.Line(sku, 3, List.of(new Quotes.Tier(1, suggested))),
                                new Quotes.Line(bare, 4, List.of(new Quotes.Tier(1, new BigDecimal("5000"))))))));
        assertThat(draft.priceCheck().ready()).isFalse();
        assertThat(draft.priceCheck().lines().get(1).tiers().getFirst().verdict()).isEqualTo("NO_COST");

        assertThatThrownBy(() -> quotes.send(sales, draft.id(), draft.version()))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> {
                    BusinessException refusal = (BusinessException) e;
                    assertThat(refusal.errorCode()).isEqualTo(ErrorCode.QUOTE_PRICING_NOT_READY);
                    assertThat(refusal.details().get("lines")).isEqualTo(List.of(Map.of("lineNo", 2, "sku", bare,
                            "cartons", 1, "reason", "NO_COST")));
                });
        assertThat(quotes.get(sales, draft.id()).status()).isEqualTo(QuoteStatus.DRAFT);

        Quotes.QuoteView unpriced = quotes.create(sales, com.stockflow.support.QuoteProjects.create(jdbc,
                UUID.randomUUID(), customerId, new Quotes.Draft(Instant.now().plus(7, ChronoUnit.DAYS), null,
                        List.of(new Quotes.Line(bare, 4, List.of(), true)))));
        assertThat(unpriced.lines().getFirst().tiers()).as("nothing to start from").isEmpty();
    }

    @Test
    @DisplayName("A line without tiers starts from its suggested price; a cost published prices the unpriced drafts")
    void suggestedPrices() {
        Quotes.QuoteView started = quotes.create(sales, com.stockflow.support.QuoteProjects.create(jdbc,
                UUID.randomUUID(), customerId, new Quotes.Draft(Instant.now().plus(7, ChronoUnit.DAYS), null,
                        List.of(new Quotes.Line(sku, 3, List.of())))));
        assertThat(started.lines().getFirst().tiers()).extracting(Quotes.Tier::minQuantity).containsExactly(3);
        assertThat(started.lines().getFirst().tiers().getFirst().unitPrice()).isEqualByComparingTo(suggested);
        assertThat(started.priceCheck().needsApproval()).isFalse();

        String later = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, PER_CARTON).sku();
        Quotes.QuoteView waitingForCost = quotes.create(sales, com.stockflow.support.QuoteProjects.create(jdbc,
                UUID.randomUUID(), customerId, new Quotes.Draft(Instant.now().plus(7, ChronoUnit.DAYS), null,
                        List.of(new Quotes.Line(later, 4, List.of(), true)))));
        assertThat(waitingForCost.lines().getFirst().tiers()).isEmpty();
        UUID published = CostSheetRows.cover(jdbc, tx, entityManager, later, COST);
        tx.executeWithoutResult(s -> events.publishEvent(new CostSheetPublished(published, later, customerId,
                LocalDate.now().plusYears(1), "ENTERED", null, List.of(), false, sales.userId(), Instant.now())));

        Await.until("the unpriced line took its suggested price", java.time.Duration.ofSeconds(20), () ->
                !quotes.get(sales, waitingForCost.id()).lines().getFirst().tiers().isEmpty());
        Quotes.LineView priced = quotes.get(sales, waitingForCost.id()).lines().getFirst();
        assertThat(priced.tiers()).extracting(Quotes.Tier::minQuantity).containsExactly(4);
        assertThat(priced.tiers().getFirst().unitPrice()).isEqualByComparingTo(suggested);
    }

    @Test
    @DisplayName("Approve and keep as the SKU's band: the band in the same transaction, other drafts follow at once")
    void approvedPricesBecomeTheSkusBand() {
        BigDecimal price = floor.subtract(BigDecimal.TEN);
        Quotes.QuoteView waiting = sent(drafted(price));
        Quotes.QuoteView other = drafted(price);
        assertThat(other.priceCheck().needsApproval()).isTrue();
        UUID reviewId = waiting.priceReview().id();

        assertThatThrownBy(() -> quotes.approvePrice(manager, waiting.id(), waiting.version(), null, false,
                new Quotes.SetSkuBand(null))).as("the band needs a reason").isInstanceOf(BusinessException.class);

        Quotes.QuoteView approved = quotes.approvePrice(manager, waiting.id(), waiting.version(), "Gia thi truong",
                false, new Quotes.SetSkuBand(null));

        assertThat(approved.status()).isEqualTo(QuoteStatus.SENT);
        Map<String, Object> band = jdbc.queryForMap("SELECT min_markup_percent, from_price_review_id, reason "
                + "FROM ordering.sku_margin_override WHERE cost_sheet_id = ?", sheetId);
        BigDecimal expectedMin = price.subtract(BigDecimal.valueOf(COST)).multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(COST), 2, java.math.RoundingMode.FLOOR);
        assertThat(band.get("from_price_review_id")).isEqualTo(reviewId);
        assertThat(band.get("reason")).isEqualTo("Gia thi truong");
        BigDecimal newMin = jdbc.queryForObject("""
                SELECT coalesce(b.min_markup_percent, o.min_markup_percent)
                  FROM ordering.sku_margin_override o
                  LEFT JOIN ordering.sku_margin_override_break b ON b.override_id = o.id AND b.min_cartons = 1
                 WHERE o.cost_sheet_id = ?""", BigDecimal.class, sheetId);
        assertThat(newMin).isEqualByComparingTo(expectedMin);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.margin_policy_change WHERE "
                + "quote_price_review_id = ? AND layer = 'SKU'", Integer.class, reviewId)).isPositive();
        Quotes.PriceCheckView followed = quotes.get(sales, other.id()).priceCheck();
        assertThat(followed.needsApproval()).as("the other draft of the SKU follows the new band at once").isFalse();
        assertThat(followed.lines().getFirst().tiers().getFirst().floorUnitPrice()).isLessThanOrEqualTo(price);
    }

    @Test
    @DisplayName("The band refused - its cost sheet replaced meanwhile - rolls the whole approval back")
    void aRefusedBandRollsTheApprovalBack() {
        Quotes.QuoteView waiting = sent(drafted(floor.subtract(BigDecimal.ONE)));
        CostSheetRows.cover(jdbc, tx, entityManager, sku, COST);   // supersedes the sheet the review read

        assertThatThrownBy(() -> quotes.approvePrice(manager, waiting.id(), waiting.version(), "Gia thi truong",
                false, new Quotes.SetSkuBand(null)))
                .extracting(QuotePriceApprovalIntegrationTest::code).isEqualTo(ErrorCode.COST_SHEET_SUPERSEDED);

        assertThat(reviewOutcome(waiting.id())).isEqualTo("PENDING");
        assertThat(quotes.get(sales, waiting.id()).priceReviewPending()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.sku_margin_override WHERE cost_sheet_id = ?",
                Integer.class, sheetId)).isZero();
    }

    @Test
    @DisplayName("A rejection or a withdrawal hands the draft back without its bands; a cancellation closes the review")
    void backToDraftClearsTheBands() {
        Quotes.QuoteView waiting = sent(drafted(floor.subtract(BigDecimal.ONE)));

        Quotes.QuoteView rejected = quotes.rejectPrice(manager, waiting.id(), waiting.version(), "Gia qua thap");

        assertThat(rejected.status()).isEqualTo(QuoteStatus.DRAFT);
        assertThat(rejected.priceReview().reason()).isEqualTo("Gia qua thap");
        assertThat(tierRow(rejected.id()).get("band_snapshot_at")).isNull();
        assertThat(rejected.priceCheck().snapshot()).isFalse();

        Quotes.QuoteView again = sent(rejected);
        Quotes.QuoteView withdrawn = quotes.withdrawPriceReview(sales, again.id(), again.version());
        assertThat(reviewOutcome(again.id())).isEqualTo("WITHDRAWN");
        assertThat(tierRow(withdrawn.id()).get("band_snapshot_at")).isNull();

        Quotes.QuoteView third = sent(withdrawn);
        Quotes.QuoteView cancelled = quotes.cancel(sales, third.id(), third.version(), "Khach khong mua nua");
        assertThat(cancelled.status()).isEqualTo(QuoteStatus.CANCELLED);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.quote_price_review WHERE quote_id = ? "
                + "AND outcome = 'PENDING'", Integer.class, third.id())).isZero();
    }

    @Test
    @DisplayName("A policy change never moves a quote sent, and moves a draft at once")
    void aPolicyChangeMovesDraftsOnly() {
        Quotes.QuoteView sentQuote = sent(drafted(suggested));
        Quotes.QuoteView draft = drafted(suggested);

        marginPolicies.putOverride(sheetId, new MarginPolicyService.PutOverrideCommand(null, new BigDecimal("200"),
                new BigDecimal("300"), Map.of(), "Tang bien", null), manager.userId());

        Quotes.PriceCheckView kept = quotes.get(sales, sentQuote.id()).priceCheck();
        assertThat(kept.snapshot()).isTrue();
        assertThat(kept.lines().getFirst().tiers().getFirst().verdict()).isEqualTo("AT_OR_ABOVE_SUGGESTED");
        assertThat(tierRow(sentQuote.id()).get("price_zone")).isEqualTo("AT_OR_ABOVE_SUGGESTED");
        Quotes.PriceCheckView moved = quotes.get(sales, draft.id()).priceCheck();
        assertThat(moved.lines().getFirst().tiers().getFirst().verdict()).isEqualTo("BELOW_FLOOR");
        assertThat(moved.needsApproval()).isTrue();
    }

    /**
     * What a send needs since the shipping fee plan of 2026-12-01 - the delivery address, the origin warehouse, the
     * surcharges and a matching budget estimate (VC-2, VC-7, VC-9, VC-14) - made before each send here.
     */
    private com.stockflow.support.SendableQuotes sendable() {
        return new com.stockflow.support.SendableQuotes(quotes, freightBudgets, freightCustomers, jdbc, tx, entityManager);
    }
}
