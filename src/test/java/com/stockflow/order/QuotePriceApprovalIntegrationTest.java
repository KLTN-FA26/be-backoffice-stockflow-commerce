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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
 * cost only with a reason), rejects it or Sales withdraw it; a break with no cost refuses the send naming it; a policy change
 * moves drafts at once and never a quote sent; a cost published prices the drafts' unpriced lines. Security is off in
 * this context: the caller is passed in, as the controller does; who holds the approval is pinned by
 * {@code PermissionMatrixTest}.</p>
 *
 * <p>D1 (QUYET-DINH-16-12): a review is judged on the costs of the approval day - measured again under the quote's lock
 * and the cost sheets' locks, frozen on the quote and kept as the review's APPROVED stage, the submission kept beside
 * it; a break with no cost any more refuses the approval and leaves it waiting; two approvals, or an approval and a cost
 * entry or a withdrawal, never both land; a refusal after the first write leaves nothing written.</p>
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
        // SOAT-CODE-6 #1: due in working hours, the one figure stored and read by everyone.
        int dueHours = jdbc.queryForObject("SELECT price_review_due_hours FROM ordering.pricing_policy WHERE id = 1",
                Integer.class);
        assertThat(waiting.priceReview().dueAt()).isEqualTo(com.stockflow.common.domain.BusinessHours.standard()
                .plusWorkingHours(waiting.priceReview().submittedAt(), dueHours));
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
        assertThatThrownBy(() -> quotes.approvePrice(sales, waiting.id(), waiting.version(), null, false))
                .extracting(QuotePriceApprovalIntegrationTest::code).isEqualTo(ErrorCode.QUOTE_PRICE_REVIEW_SELF);
        // The Manager reads the cost and the margins; Sales never do.
        Quotes.PriceReviewMargins margins = quotes.priceReviewMargins(manager, waiting.id());
        assertThat(margins.belowCost()).isFalse();
        assertThat(margins.lines().getFirst().unitCost()).isEqualByComparingTo(BigDecimal.valueOf(COST));
        assertThat(margins.lines().getFirst().zone()).isEqualTo("BELOW_FLOOR");
        assertThat(margins.figuresAt()).as("a waiting review shows the costs of now").isEqualTo("NOW");
        assertThat(margins.ready()).isTrue();
        assertThat(margins.lines().getFirst().floorPrice()).isEqualByComparingTo(floor);
        assertThat(margins.lines().getFirst().submittedFloorPrice()).isEqualByComparingTo(floor);
        assertThat(margins.lines().getFirst().submittedZone()).isEqualTo("BELOW_FLOOR");

        Quotes.QuoteView approved = quotes.approvePrice(manager, waiting.id(), waiting.version(), "Khach lon", false);

        assertThat(approved.status()).isEqualTo(QuoteStatus.SENT);
        assertThat(approved.sentBy()).isEqualTo(sales.userId());
        assertThat(approved.priceReview().outcome()).isEqualTo("APPROVED");
        assertThat(approved.priceReview().reason()).as("a note not shown to Sales").isNull();
        assertThat(quotes.get(portal, approved.id()).status()).isEqualTo(QuoteStatus.SENT);
    }

    @Test
    @DisplayName("Below cost: Sales read BELOW_FLOOR; approved only with a reason")
    void belowCostNeedsAReason() {
        Quotes.QuoteView waiting = sent(drafted(COST - 1));

        assertThat(waiting.priceReviewPending()).isTrue();
        assertThat(waiting.priceCheck().lines().getFirst().tiers().getFirst().verdict()).isEqualTo("BELOW_FLOOR");
        assertThat(waiting.priceReview().lines().getFirst().tiers().getFirst().verdict()).isEqualTo("BELOW_FLOOR");
        assertThat(tierRow(waiting.id()).get("price_zone")).isEqualTo("BELOW_COST");
        assertThat(quotes.priceReviewMargins(manager, waiting.id()).belowCost()).isTrue();

        assertThatThrownBy(() -> quotes.approvePrice(manager, waiting.id(), waiting.version(), " ", false))
                .extracting(QuotePriceApprovalIntegrationTest::code)
                .isEqualTo(ErrorCode.QUOTE_BELOW_COST_REASON_REQUIRED);
        assertThat(reviewOutcome(waiting.id())).as("the refusal left it waiting").isEqualTo("PENDING");

        Quotes.QuoteView approved = quotes.approvePrice(manager, waiting.id(), waiting.version(), "Thanh ly hang ton",
                true);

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

    // ---- D1: the costs of the approval day -------------------------------------------------------------------------

    /** Where the price stands against the costs of the approval day, the cost having moved since the submission. */
    enum Moved {
        /** The cost fell: the price is the new floor - approved and sent, nothing below the floor any more. */
        FELL_PRICE_AT_FLOOR("DISCRETION", false),
        /** The cost fell: the price one under the new floor. */
        FELL_PRICE_FLOOR_MINUS_ONE("BELOW_FLOOR", false),
        /** The cost rose to the price. */
        ROSE_PRICE_AT_COST("BELOW_FLOOR", false),
        /** The cost rose one above the price: below cost, approved only with a reason. */
        ROSE_PRICE_COST_MINUS_ONE("BELOW_COST", true);

        final String zone;
        final boolean belowCost;

        Moved(String zone, boolean belowCost) {
            this.zone = zone;
            this.belowCost = belowCost;
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Moved.class)
    @DisplayName("D1: judged, frozen and kept on the costs of the approval day; never moved afterwards")
    void judgedOnTheCostsOfTheApprovalDay(Moved moved) {
        long newCost;
        BigDecimal price;
        UUID submittedSheet = sheetId;
        if (moved == Moved.FELL_PRICE_AT_FLOOR || moved == Moved.FELL_PRICE_FLOOR_MINUS_ONE) {
            newCost = COST - 100;
            costNow(newCost);
            BigDecimal newFloor = drafted(COST).priceCheck().lines().getFirst().tiers().getFirst().floorUnitPrice();
            submittedSheet = costNow(COST);
            price = moved == Moved.FELL_PRICE_AT_FLOOR ? newFloor : newFloor.subtract(BigDecimal.ONE);
        } else {
            price = floor.subtract(BigDecimal.ONE);
            newCost = moved == Moved.ROSE_PRICE_AT_COST ? price.longValueExact() : price.longValueExact() + 1;
        }
        Quotes.QuoteView waiting = sent(drafted(price));
        assertThat(waiting.priceReviewPending()).as("below the floor of the submission day").isTrue();
        UUID newSheet = costNow(newCost);

        Quotes.PriceReviewMargins margins = quotes.priceReviewMargins(manager, waiting.id());
        assertThat(margins.figuresAt()).isEqualTo("NOW");
        assertThat(margins.lines().getFirst().unitCost()).isEqualByComparingTo(BigDecimal.valueOf(newCost));
        assertThat(margins.lines().getFirst().submittedUnitCost()).isEqualByComparingTo(BigDecimal.valueOf(COST));
        assertThat(margins.lines().getFirst().zone()).isEqualTo(moved.zone);
        assertThat(margins.belowCost()).as("what approving would need").isEqualTo(moved.belowCost);
        String note = null;
        if (moved.belowCost) {
            assertThatThrownBy(() -> quotes.approvePrice(manager, waiting.id(), waiting.version(), null, false))
                    .extracting(QuotePriceApprovalIntegrationTest::code)
                    .isEqualTo(ErrorCode.QUOTE_BELOW_COST_REASON_REQUIRED);
            assertThat(reviewOutcome(waiting.id())).isEqualTo("PENDING");
            assertThat(approvedLines(waiting.id())).isZero();
            note = "Thanh ly hang ton";
        }

        Quotes.QuoteView approved = quotes.approvePrice(manager, waiting.id(), waiting.version(), note, false);

        assertThat(approved.status()).isEqualTo(QuoteStatus.SENT);
        assertThat(reviewOutcome(waiting.id())).isEqualTo("APPROVED");
        Map<String, Object> frozen = tierRow(waiting.id());
        assertThat(frozen.get("price_zone")).isEqualTo(moved.zone);
        assertThat(frozen.get("cost_sheet_id")).isEqualTo(newSheet);
        assertThat((BigDecimal) frozen.get("unit_cost")).isEqualByComparingTo(BigDecimal.valueOf(newCost));
        assertThat(jdbc.queryForObject("SELECT below_cost FROM ordering.quote_price_review WHERE quote_id = ?",
                Boolean.class, waiting.id())).isEqualTo(moved.belowCost);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM ordering.quote_price_review_line l JOIN ordering.quote_price_review r
                    ON r.id = l.review_id
                 WHERE r.quote_id = ? AND l.stage = 'APPROVED' AND l.cost_sheet_id = ? AND l.unit_cost = ?
                   AND l.floor_price = ? AND l.price = ? AND l.price_zone = ?""", Integer.class, waiting.id(),
                newSheet, frozen.get("unit_cost"), frozen.get("floor_unit_price"), price, moved.zone))
                .as("the approval's figures are the quote's").isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM ordering.quote_price_review_line l JOIN ordering.quote_price_review r
                    ON r.id = l.review_id
                 WHERE r.quote_id = ? AND l.stage = 'SUBMITTED' AND l.unit_cost = ? AND l.cost_sheet_id = ?""",
                Integer.class, waiting.id(), COST, submittedSheet)).as("the submission kept as it was").isEqualTo(1);

        costNow(newCost + 500);
        assertThat(tierRow(waiting.id())).as("a cost changed afterwards never moves it").isEqualTo(frozen);
        Quotes.PriceReviewMargins after = quotes.priceReviewMargins(manager, waiting.id());
        assertThat(after.figuresAt()).isEqualTo("APPROVAL");
        assertThat(after.lines().getFirst().unitCost()).isEqualByComparingTo(BigDecimal.valueOf(newCost));
        assertThat(quotes.get(sales, waiting.id()).priceCheck().lines().getFirst().tiers().getFirst().verdict())
                .as("Sales read the approval's zone, BELOW_COST as BELOW_FLOOR")
                .isEqualTo(moved.belowCost ? "BELOW_FLOOR" : moved.zone);
    }

    @Test
    @DisplayName("D1: submitted below cost, the cost fell to the price - approved without a reason, below cost no more")
    void belowCostNoMoreOnTheApprovalDay() {
        Quotes.QuoteView waiting = sent(drafted(COST - 1));
        assertThat(jdbc.queryForObject("SELECT below_cost FROM ordering.quote_price_review WHERE quote_id = ?",
                Boolean.class, waiting.id())).isTrue();
        costNow(COST - 1);

        Quotes.QuoteView approved = quotes.approvePrice(manager, waiting.id(), waiting.version(), null, false);

        assertThat(approved.status()).isEqualTo(QuoteStatus.SENT);
        assertThat(tierRow(waiting.id()).get("price_zone")).isEqualTo("BELOW_FLOOR");
        assertThat(jdbc.queryForObject("SELECT below_cost FROM ordering.quote_price_review WHERE quote_id = ?",
                Boolean.class, waiting.id())).isFalse();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM ordering.quote_price_review_line l JOIN ordering.quote_price_review r
                    ON r.id = l.review_id WHERE r.quote_id = ? AND l.stage = 'SUBMITTED' AND l.price_zone = 'BELOW_COST'""",
                Integer.class, waiting.id())).as("submitted below cost, kept so").isEqualTo(1);
    }

    @Test
    @DisplayName("D1: the cost lapsed while it waited - the approval is refused, not ready, and the review keeps waiting")
    void aLapsedCostRefusesTheApproval() {
        Quotes.QuoteView waiting = sent(drafted(floor.subtract(BigDecimal.ONE)));
        LocalDate today = LocalDate.now(com.stockflow.common.domain.BusinessCalendar.ZONE);
        CostSheetRows.sheet(jdbc, tx, sku, accountant(), today.minusDays(30), today.minusDays(1),
                new long[][] {{1, COST}});

        Quotes.PriceReviewMargins margins = quotes.priceReviewMargins(manager, waiting.id());
        assertThat(margins.ready()).isFalse();
        assertThat(margins.figuresAt()).isEqualTo("SUBMISSION");
        assertThatThrownBy(() -> quotes.approvePrice(manager, waiting.id(), waiting.version(), "Khach lon", false))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> {
                    assertThat(code(e)).isEqualTo(ErrorCode.QUOTE_PRICING_NOT_READY);
                    assertThat(((BusinessException) e).details().get("lines")).isEqualTo(List.of(Map.of("lineNo", 1,
                            "sku", sku, "cartons", 1, "reason", "COST_EXPIRED")));
                });
        assertThat(reviewOutcome(waiting.id())).isEqualTo("PENDING");
        assertThat(approvedLines(waiting.id())).isZero();
        assertThat(quotes.get(sales, waiting.id()).priceReviewPending()).isTrue();
    }

    @Test
    @DisplayName("D1: an approval refused after its first writes leaves nothing written")
    void aRefusalAfterTheWritesLeavesNothing() {
        Quotes.QuoteView waiting = sent(drafted(floor.subtract(BigDecimal.ONE)));
        costNow(COST + 50);
        Map<String, Object> before = tierRow(waiting.id());
        // The quote's own row refuses to become SENT: by then the bands of now are flushed and the review approved.
        tx.executeWithoutResult(s -> {
            jdbc.execute("CREATE TABLE public.test_refused_quote (id UUID PRIMARY KEY)");
            jdbc.update("INSERT INTO public.test_refused_quote (id) VALUES (?)", waiting.id());
            jdbc.execute("""
                    CREATE FUNCTION public.test_refuse_quote_sent() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF EXISTS (SELECT 1 FROM public.test_refused_quote r WHERE r.id = NEW.id) THEN
                            RAISE EXCEPTION 'refused by the test' USING ERRCODE = 'P0001';
                        END IF;
                        RETURN NEW;
                    END $$""");
            jdbc.execute("CREATE TRIGGER test_refuse_quote_sent BEFORE UPDATE OF status ON ordering.quote "
                    + "FOR EACH ROW WHEN (NEW.status = 'SENT') EXECUTE FUNCTION public.test_refuse_quote_sent()");
        });
        try {
            assertThatThrownBy(() -> quotes.approvePrice(manager, waiting.id(), waiting.version(), "Khach lon",
                    false)).isNotNull();
        } finally {
            tx.executeWithoutResult(s -> {
                jdbc.execute("DROP TRIGGER IF EXISTS test_refuse_quote_sent ON ordering.quote");
                jdbc.execute("DROP FUNCTION IF EXISTS public.test_refuse_quote_sent()");
                jdbc.execute("DROP TABLE IF EXISTS public.test_refused_quote");
            });
        }

        assertThat(tierRow(waiting.id())).as("the bands of the submission, untouched").isEqualTo(before);
        assertThat(reviewOutcome(waiting.id())).isEqualTo("PENDING");
        assertThat(approvedLines(waiting.id())).isZero();
        Quotes.QuoteView still = quotes.get(sales, waiting.id());
        assertThat(still.status()).isEqualTo(QuoteStatus.DRAFT);
        assertThat(still.priceReviewPending()).isTrue();
        // And it can still be approved, on the figures of now.
        assertThat(quotes.approvePrice(manager, waiting.id(), still.version(), "Khach lon", false).status())
                .isEqualTo(QuoteStatus.SENT);
        assertThat((BigDecimal) tierRow(waiting.id()).get("unit_cost")).isEqualByComparingTo(
                BigDecimal.valueOf(COST + 50));
    }

    @Test
    @DisplayName("D1: two approvals at once - exactly one lands, no deadlock")
    void twoApprovalsAtOnce() throws Exception {
        Quotes.QuoteView waiting = sent(drafted(floor.subtract(BigDecimal.ONE)));
        CurrentUser other = staff(Role.SALES_MANAGER);
        List<Object> outcomes = race(
                () -> quotes.approvePrice(manager, waiting.id(), waiting.version(), "Khach lon", false),
                () -> quotes.approvePrice(other, waiting.id(), waiting.version(), "Khach quen", false));

        assertThat(outcomes).filteredOn(o -> o instanceof Quotes.QuoteView).hasSize(1);
        assertThat(outcomes).filteredOn(o -> o instanceof BusinessException).hasSize(1);
        assertThat(quotes.get(sales, waiting.id()).status()).isEqualTo(QuoteStatus.SENT);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.quote_price_review WHERE quote_id = ? "
                + "AND outcome = 'APPROVED'", Integer.class, waiting.id())).isEqualTo(1);
        assertThat(approvedLines(waiting.id())).isEqualTo(1);
    }

    @Test
    @DisplayName("D1: an approval racing a new cost - both finish, and the quote carries exactly what the review approved")
    void anApprovalRacingANewCost() throws Exception {
        Quotes.QuoteView waiting = sent(drafted(floor.subtract(BigDecimal.ONE)));
        UUID enteredBy = accountant();
        LocalDate today = LocalDate.now(com.stockflow.common.domain.BusinessCalendar.ZONE);
        List<Object> outcomes = race(
                () -> quotes.approvePrice(manager, waiting.id(), waiting.version(), "Khach lon", false),
                () -> CostSheetRows.sheet(jdbc, tx, sku, enteredBy, today, today.plusYears(1),
                        new long[][] {{1, COST + 200}}));

        assertThat(outcomes).allMatch(o -> !(o instanceof Throwable));
        Map<String, Object> frozen = tierRow(waiting.id());
        assertThat(((BigDecimal) frozen.get("unit_cost")).longValueExact()).isIn(COST, COST + 200);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM ordering.quote_price_review_line l JOIN ordering.quote_price_review r
                    ON r.id = l.review_id
                 WHERE r.quote_id = ? AND l.stage = 'APPROVED' AND l.cost_sheet_id = ? AND l.unit_cost = ?
                   AND l.price_zone = ?""", Integer.class, waiting.id(), frozen.get("cost_sheet_id"),
                frozen.get("unit_cost"), frozen.get("price_zone"))).isEqualTo(1);
    }

    @Test
    @DisplayName("D1: an approval racing the withdrawal - exactly one lands, no deadlock")
    void anApprovalRacingTheWithdrawal() throws Exception {
        Quotes.QuoteView waiting = sent(drafted(floor.subtract(BigDecimal.ONE)));
        List<Object> outcomes = race(
                () -> quotes.approvePrice(manager, waiting.id(), waiting.version(), "Khach lon", false),
                () -> quotes.withdrawPriceReview(sales, waiting.id(), waiting.version()));

        assertThat(outcomes).filteredOn(o -> o instanceof Quotes.QuoteView).hasSize(1);
        assertThat(outcomes).filteredOn(o -> o instanceof BusinessException).hasSize(1);
        Quotes.QuoteView now = quotes.get(sales, waiting.id());
        if (now.status() == QuoteStatus.SENT) {
            assertThat(reviewOutcome(waiting.id())).isEqualTo("APPROVED");
            assertThat(approvedLines(waiting.id())).isEqualTo(1);
        } else {
            assertThat(now.priceReviewPending()).isFalse();
            assertThat(reviewOutcome(waiting.id())).isEqualTo("WITHDRAWN");
            assertThat(approvedLines(waiting.id())).isZero();
            assertThat(tierRow(waiting.id()).get("band_snapshot_at")).isNull();
        }
    }

    /** Runs both at once, from one barrier; each one's result, or what it threw. */
    private static List<Object> race(java.util.concurrent.Callable<?> first, java.util.concurrent.Callable<?> second)
            throws Exception {
        java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            List<java.util.concurrent.Future<Object>> runs = new java.util.ArrayList<>();
            for (java.util.concurrent.Callable<?> task : List.of(first, second)) {
                runs.add(pool.submit(() -> {
                    start.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    try {
                        return (Object) task.call();
                    } catch (Exception e) {
                        return e;
                    }
                }));
            }
            List<Object> outcomes = new java.util.ArrayList<>();
            for (java.util.concurrent.Future<Object> run : runs) {
                outcomes.add(run.get(60, java.util.concurrent.TimeUnit.SECONDS));
            }
            return outcomes;
        } finally {
            pool.shutdownNow();
        }
    }

    /** A sheet of {@code unitCost} from 1 carton in force from today, superseding the SKU's; its id. */
    private UUID costNow(long unitCost) {
        LocalDate today = LocalDate.now(com.stockflow.common.domain.BusinessCalendar.ZONE);
        return CostSheetRows.sheet(jdbc, tx, sku, accountant(), today, today.plusYears(1),
                new long[][] {{1, unitCost}});
    }

    private UUID accountant() {
        return tx.execute(s -> ReferenceRows.user(entityManager));
    }

    private int approvedLines(UUID quoteId) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM ordering.quote_price_review_line l JOIN ordering.quote_price_review r
                    ON r.id = l.review_id WHERE r.quote_id = ? AND l.stage = 'APPROVED'""", Integer.class, quoteId);
    }

    /**
     * What a send needs since the shipping fee plan of 2026-12-01 - the delivery address, the origin warehouse, the
     * surcharges and a matching budget estimate (VC-2, VC-7, VC-9, VC-14) - made before each send here.
     */
    private com.stockflow.support.SendableQuotes sendable() {
        return new com.stockflow.support.SendableQuotes(quotes, freightBudgets, freightCustomers, jdbc, tx, entityManager);
    }
}
