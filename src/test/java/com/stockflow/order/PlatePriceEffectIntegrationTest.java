package com.stockflow.order;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveAddressCommand;
import com.stockflow.design.spi.PlateSets;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.PlatePriceService;
import com.stockflow.order.internal.service.PlateSetService;
import com.stockflow.order.internal.service.PlateWork;
import com.stockflow.order.internal.service.PricingRequestReads;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.product.internal.service.PrintProductTypeService;
import com.stockflow.support.AdvisoryLockRace;
import com.stockflow.support.Await;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.DrawnQuotes;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PlateSetRows;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.RevisionSkus;
import com.stockflow.support.SendableQuotes;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What the plate price list does to plate sets and to what Sales read (owner decision 23/12/2026): plates decided at an
 * approval take the listed price times how many are made, decided without a price they wait and are priced when it is
 * saved, a changed price moves only the sets nobody pays yet, and an approval racing a save never misses the price.
 * On DRY_OFFSET (kept plates) and OFFSET (made for every run), whose demo prices are put back after each test: the
 * database is shared with the other test classes. Security is off: the caller is passed in.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false"})
class PlatePriceEffectIntegrationTest {

    private static final Duration ASYNC = Duration.ofSeconds(20);
    /** Kept plates; no demo set is on it. */
    private static final String METHOD = "DRY_OFFSET";
    private static final String PER_RUN = "OFFSET";
    private static final BigDecimal PRICE = new BigDecimal("400000");
    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");

    @Autowired PlatePriceService prices;
    @Autowired PlateSetService plateSets;
    @Autowired PlateSets choices;
    @Autowired PrintProductTypeService productTypes;
    @Autowired PricingRequestReads requestReads;
    @Autowired Quotes quotes;
    @Autowired DrawnQuotes drawnQuotes;
    @Autowired CustomerService customers;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;
    @Autowired DataSource dataSource;

    private CurrentUser sales;
    private UUID manager;
    private UUID coordinator;
    private UUID customerId;
    private BigDecimal seeded;

    @BeforeEach
    void setUp() {
        UUID salesId = user();
        sales = new CurrentUser(salesId, "sales-" + salesId, Set.of(Role.SALES_STAFF), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        manager = user();
        coordinator = user();
        UUID portalUser = user();
        customerId = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, phone, status, version, created_at)
                VALUES (?, ?, 'Cong ty Bang Gia Khuon', ?, '0901234567', 'ACTIVE', 0, NOW())""",
                customerId, portalUser, "plate-price-" + customerId + "@example.com"));
        customers.addAddress(customerId, salesId, true, new SaveAddressCommand("SHIPPING", "Nguyen Van A",
                "0901234567", "1 Le Loi", null, "26734", "Ben Nghe", "79", "Ho Chi Minh", "VN", null, true, null));
        seeded = method().general().unitPrice();
        clear();
    }

    @AfterEach
    void putBack() {
        clear();
        save(null, seeded);
    }

    private UUID user() {
        return tx.execute(s -> ReferenceRows.user(entityManager));
    }

    private PlatePriceService.MethodView method() {
        return method(METHOD);
    }

    private PlatePriceService.MethodView method(String code) {
        return prices.list().methods().stream().filter(m -> code.equals(m.code())).findFirst().orElseThrow();
    }

    private void clear() {
        PlatePriceService.MethodView listed = method();
        if (listed.general() != null) {
            prices.delete(listed.general().id(), listed.general().version(), manager);
        }
        listed.byProductType().forEach(row -> prices.delete(row.id(), row.version(), manager));
    }

    private void save(UUID type, BigDecimal price) {
        save(METHOD, type, price);
    }

    private void save(String code, UUID type, BigDecimal price) {
        PlatePriceService.MethodView listed = method(code);
        Long version = type == null ? listed.general() == null ? null : Long.valueOf(listed.general().version())
                : listed.byProductType().stream().filter(row -> row.productTypeId().equals(type)).findFirst()
                        .map(row -> row.version()).orElse(null);
        prices.put(new PlatePriceService.PutCommand(code, type, price, version, "test"), manager);
    }

    /** A SKU just issued from a design, with no plate set yet: a revision of a design of its own. */
    private CustomerSkuRows.Issued issued() {
        return RevisionSkus.revise(jdbc, tx, entityManager, customerId, parent(), 4);
    }

    private CustomerSkuRows.Issued parent() {
        return CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customerId, 10);
    }

    /** The approval of {@code sku}'s design writing the coordinator's choice, 4 plates in its snapshot. */
    private UUID approve(CustomerSkuRows.Issued sku, UUID parentSnapshot, PlateSets.Choice choice, Integer partial) {
        return tx.execute(s -> choices.record(new PlateSets.RecordPlates(sku.id(), sku.sku(), sku.snapshotId(), METHOD,
                4, parentSnapshot, choice, partial, coordinator)));
    }

    private UUID approveNew(CustomerSkuRows.Issued sku) {
        return approve(sku, null, PlateSets.Choice.NEW, null);
    }

    private Map<String, Object> row(UUID set) {
        return jdbc.queryForMap("SELECT cost, unit_price, plate_count, version FROM ordering.plate_set WHERE id = ?",
                set);
    }

    private BigDecimal costOf(UUID set) {
        return (BigDecimal) row(set).get("cost");
    }

    private void awaitCost(UUID set, String cost) {
        Await.until("set " + set + " priced at " + cost, ASYNC, () -> costOf(set) != null
                && costOf(set).compareTo(new BigDecimal(cost)) == 0);
    }

    private Quotes.Draft draft(String sku) {
        return new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null, List.of(new Quotes.Line(sku, 3,
                List.of(new Quotes.Tier(2, new BigDecimal("3000"))))), null, List.of());
    }

    /** The same draft, its plate fee typed by Sales. */
    private Quotes.Draft draft(String sku, String plateFee) {
        Quotes.Draft plain = draft(sku);
        return new Quotes.Draft(plain.validUntil(), null, plain.lines(), null, List.of(new Quotes.Fee(
                FeeKind.PLATE_FEE, sku, new BigDecimal(plateFee))));
    }

    private BigDecimal plateFeeOf(UUID quote) {
        return jdbc.query("SELECT amount FROM ordering.quote_fee_line WHERE quote_id = ? AND kind = 'PLATE_FEE'",
                (rs, i) -> rs.getBigDecimal(1), quote).stream().findFirst().orElse(null);
    }

    private void awaitPlateFee(UUID quote, String amount) {
        Await.until("quote " + quote + " charges " + amount, ASYNC, () -> plateFeeOf(quote) != null
                && plateFeeOf(quote).compareTo(new BigDecimal(amount)) == 0);
    }

    private Quotes.PlateFeeCheck plateFee(Quotes.QuoteView quote) {
        return quote.priceCheck().plateFees().getFirst();
    }

    private PlateWork askedOf(PricingRequest request) {
        return requestReads.detail(sales, request).lines().getFirst().plates();
    }

    @Test
    @DisplayName("Approved with new plates: the listed price times the design's plates; part of them: times those made; "
            + "the parent's plates used again: nothing made, no cost of its own")
    void whatAnApprovalCosts() {
        save(null, PRICE);
        CustomerSkuRows.Issued first = issued();
        UUID whole = approveNew(first);
        assertThat(costOf(whole)).isEqualByComparingTo("1600000");
        assertThat((BigDecimal) row(whole).get("unit_price")).isEqualByComparingTo(PRICE);

        tx.executeWithoutResult(s -> PlateSetRows.made(jdbc, whole, DemoData.WAREHOUSE_HCM, LocalDate.now(VIETNAM)));
        UUID partial = approve(RevisionSkus.revise(jdbc, tx, entityManager, customerId, first, 4), first.snapshotId(),
                PlateSets.Choice.PARTIAL, 1);
        assertThat(costOf(partial)).as("one plate of four").isEqualByComparingTo("400000");

        UUID reused = approve(RevisionSkus.revise(jdbc, tx, entityManager, customerId, first, 4), first.snapshotId(),
                PlateSets.Choice.REUSE_PARENT, null);
        assertThat(reused).isEqualTo(whole);
        assertThat(costOf(whole)).isEqualByComparingTo("1600000");
    }

    @Test
    @DisplayName("Plates made for every run cost their method's price times the plates, and follow a changed price: every "
            + "run pays anew")
    void perRun() {
        BigDecimal listed = method(PER_RUN).general().unitPrice();
        CustomerSkuRows.Issued sku = issued();
        UUID set = tx.execute(s -> choices.record(new PlateSets.RecordPlates(sku.id(), sku.sku(), sku.snapshotId(),
                PER_RUN, 2, null, PlateSets.Choice.PER_RUN, null, coordinator)));
        assertThat(costOf(set)).isEqualByComparingTo(listed.multiply(BigDecimal.TWO));
        try {
            save(PER_RUN, null, listed.add(BigDecimal.TEN));
            awaitCost(set, listed.add(BigDecimal.TEN).multiply(BigDecimal.TWO).toPlainString());
        } finally {
            save(PER_RUN, null, listed);
        }
    }

    @Test
    @DisplayName("The price of the variant's print product type wins over the general one, at the approval and on the "
            + "approval screen")
    void theTypeWins() {
        UUID kraft = jdbc.queryForObject("SELECT id FROM product.print_product_types WHERE code = 'CUP_KRAFT'",
                UUID.class);
        save(null, PRICE);
        save(kraft, new BigDecimal("650000"));
        CustomerSkuRows.Issued typed = issued();
        productTypes.chooseType(typed.sourceVariantId(), kraft, null, "test", manager);
        CustomerSkuRows.Issued untyped = issued();

        assertThat(choices.optionsFor(METHOD, null, typed.sourceVariantId()).unitPrice()).isEqualByComparingTo("650000");
        assertThat(choices.optionsFor(METHOD, null, untyped.sourceVariantId()).unitPrice()).isEqualByComparingTo(PRICE);
        UUID ofKraft = approveNew(typed);
        UUID general = approveNew(untyped);
        assertThat(costOf(ofKraft)).isEqualByComparingTo("2600000");
        assertThat(costOf(general)).isEqualByComparingTo("1600000");

        save(null, new BigDecimal("500000"));
        awaitCost(general, "2000000");
        assertThat(costOf(ofKraft)).as("the general price is not its price").isEqualByComparingTo("2600000");
    }

    @Test
    @DisplayName("Approved with no price: nothing is blocked, the Sales Managers are told, the quote waits; the price "
            + "saved, the set is priced, the draft takes the plate fee by itself and goes out")
    void waitsForItsPrice() {
        CustomerSkuRows.Issued sku = issued();
        UUID set = approveNew(sku);
        assertThat(row(set)).containsEntry("cost", null).containsEntry("unit_price", null);
        assertThat(method().waitingSets()).isPositive();
        Await.until("the Sales Managers told", ASYNC, () -> jdbc.queryForObject("SELECT count(*) FROM "
                + "notification.user_notification WHERE dedupe_key LIKE ?", Integer.class,
                "plate-price-missing:" + METHOD + ":%") > 0);

        Quotes.QuoteView unpriced = drawnQuotes.create(sales, customerId, draft(sku.sku()));
        assertThat(plateFee(unpriced).reason()).isEqualTo("PLATE_COST_MISSING");
        assertThat(plateFee(unpriced).makings()).as("Sales still read what is made").singleElement().satisfies(m -> {
            assertThat(m.plateCount()).isEqualTo(4);
            assertThat(m.amount()).isNull();
        });
        assertThatThrownBy(() -> new SendableQuotes(quotes).send(sales, unpriced.id(), unpriced.version()))
                .satisfies(e -> assertThat(((BusinessException) e).errorCode())
                        .isEqualTo(ErrorCode.QUOTE_PRICING_NOT_READY));

        save(null, PRICE);
        awaitCost(set, "1600000");
        assertThat(jdbc.queryForMap("""
                SELECT changed_by, note FROM ordering.plate_set_change WHERE plate_set_id = ?
                   AND action = 'COST_CORRECTED'""", set)).containsEntry("changed_by", manager)
                .hasEntrySatisfying("note", note -> assertThat((String) note).contains("4 x 400000"));
        awaitPlateFee(unpriced.id(), "1600000");
        assertThatThrownBy(() -> new SendableQuotes(quotes).send(sales, unpriced.id(), unpriced.version()))
                .as("whoever still sees the total without it is told the quote changed")
                .satisfies(e -> assertThat(((BusinessException) e).errorCode()).isEqualTo(ErrorCode.OPTIMISTIC_LOCK));
        Quotes.QuoteView priced = quotes.get(sales, unpriced.id());
        assertThat(priced.fees()).singleElement().satisfies(fee -> {
            assertThat(fee.sku()).isEqualTo(sku.sku());
            assertThat(fee.taxRate()).as("taxed as an edit would").isNotNull();
        });
        Quotes.QuoteView sent = new SendableQuotes(quotes).send(sales, priced.id(), priced.version());
        assertThat(sent.status()).isEqualTo(QuoteStatus.SENT);
    }

    @Test
    @DisplayName("A price changed: a draft whose plate fee was left as filled follows it, one Sales typed and one waiting "
            + "for its price review keep theirs, and a quote already sent reads what it was sent with")
    void whichQuotesAChangeMoves() {
        save(null, PRICE);
        CustomerSkuRows.Issued followed = issued();
        CustomerSkuRows.Issued typed = issued();
        CustomerSkuRows.Issued reviewed = issued();
        CustomerSkuRows.Issued gone = issued();
        List.of(followed, typed, reviewed, gone).forEach(this::approveNew);
        UUID follows = drawnQuotes.create(sales, customerId, draft(followed.sku())).id();
        UUID keeps = drawnQuotes.create(sales, customerId, draft(typed.sku(), "3000000")).id();
        Quotes.QuoteView low = drawnQuotes.create(sales, customerId, draft(reviewed.sku(), "1000000"));
        Quotes.QuoteView waiting = new SendableQuotes(quotes).send(sales, low.id(), low.version());
        assertThat(waiting.priceReviewPending()).isTrue();
        Quotes.QuoteView drawn = drawnQuotes.create(sales, customerId, draft(gone.sku()));
        UUID sent = new SendableQuotes(quotes).send(sales, drawn.id(), drawn.version()).id();
        long keptVersion = quotes.get(sales, keeps).version();
        long waitingVersion = quotes.get(sales, waiting.id()).version();

        save(null, new BigDecimal("500000"));
        awaitPlateFee(follows, "2000000");
        assertThat(plateFeeOf(keeps)).isEqualByComparingTo("3000000");
        assertThat(quotes.get(sales, keeps).version()).as("nothing changed on it").isEqualTo(keptVersion);
        assertThat(plateFeeOf(waiting.id())).isEqualByComparingTo("1000000");
        assertThat(quotes.get(sales, waiting.id()).version()).isEqualTo(waitingVersion);
        assertThat(plateFeeOf(sent)).isEqualByComparingTo("1600000");
    }

    @Test
    @DisplayName("A price changed moves a set nobody pays yet; a made one and one corrected by hand keep what they cost, "
            + "and a price removed changes nothing")
    void whomAChangeMoves() {
        save(null, PRICE);
        UUID owed = approveNew(issued());
        UUID made = approveNew(issued());
        tx.executeWithoutResult(s -> PlateSetRows.made(jdbc, made, DemoData.WAREHOUSE_HCM, LocalDate.now(VIETNAM)));
        UUID corrected = approveNew(issued());
        plateSets.correctCost(corrected, ((Number) row(corrected).get("version")).longValue(),
                new BigDecimal("1000000"), "agreed with the workshop", manager);
        assertThat(row(corrected).get("unit_price")).as("off the list").isNull();

        save(null, new BigDecimal("500000"));
        awaitCost(owed, "2000000");
        assertThat(costOf(made)).isEqualByComparingTo("1600000");
        assertThat(costOf(corrected)).isEqualByComparingTo("1000000");

        clear();
        assertThat(costOf(owed)).isEqualByComparingTo("2000000");
        assertThat(costOf(approveNew(issued()))).as("the next one waits").isNull();
    }

    @Test
    @DisplayName("A set an order carries keeps the cost its quote was sent with")
    void carriedKeepsItsCost() {
        save(null, PRICE);
        CustomerSkuRows.Issued sku = issued();
        UUID carried = approveNew(sku);
        UUID witness = approveNew(issued());
        CurrentUser portal = portal();
        Quotes.QuoteView drawn = drawnQuotes.create(sales, customerId, draft(sku.sku()));
        Quotes.QuoteView sent = new SendableQuotes(quotes).send(sales, drawn.id(), drawn.version());
        Quotes.QuoteView accepted = quotes.accept(portal, sent.id(), new Quotes.Acceptance(
                quotes.get(portal, sent.id()).version(), Map.of()));
        quotes.convert(sales, accepted.id(), new Quotes.Conversion(accepted.version(), null, null));
        assertThat(jdbc.queryForObject("SELECT fee_state FROM ordering.plate_set WHERE id = ?", String.class, carried))
                .isEqualTo("CARRIED");

        save(null, new BigDecimal("500000"));
        awaitCost(witness, "2000000");
        assertThat(costOf(carried)).isEqualByComparingTo("1600000");
        assertThat(plateFee(quotes.get(sales, sent.id())).makings()).as("the quote reads what it was sent with")
                .singleElement().satisfies(m -> {
                    assertThat(m.plateCount()).isEqualTo(4);
                    assertThat(m.unitPrice()).isEqualByComparingTo(PRICE);
                    assertThat(m.amount()).isEqualByComparingTo("1600000");
                });
    }

    private CurrentUser portal() {
        UUID user = jdbc.queryForObject("SELECT user_id FROM customer.customer WHERE id = ?", UUID.class, customerId);
        return new CurrentUser(user, "portal-" + user, Set.of(Role.CUSTOMER), Set.of(), DataScope.ALL, Set.of(),
                Set.of());
    }

    @Test
    @DisplayName("An approval and a first price at the same moment: whichever goes first, the set ends up priced")
    void theRace() throws Exception {
        for (int round = 0; round < 4; round++) {
            clear();
            CustomerSkuRows.Issued sku = issued();
            List<Runnable> both = new ArrayList<>(List.of(() -> approveNew(sku), () -> save(null, PRICE)));
            if (round % 2 == 1) {
                Collections.reverse(both);
            }
            assertThat(AdvisoryLockRace.run(dataSource, jdbc, "plate-price:" + METHOD, both))
                    .as("neither waits for the other for ever").containsOnlyNulls();
            UUID set = jdbc.queryForObject("SELECT plate_set_id FROM ordering.plate_set_sku WHERE sku = ?", UUID.class,
                    sku.sku());
            awaitCost(set, "1600000");
        }
    }

    @Test
    @DisplayName("Sales read the plates on the pricing request and on the draft quote alike: new, part, used again, no "
            + "price")
    void whatSalesRead() {
        save(null, PRICE);
        CustomerSkuRows.Issued first = issued();
        UUID whole = approveNew(first);
        PlateWork asNew = askedOf(drawnQuotes.costedRequest(customerId, draft(first.sku())));
        assertThat(asNew.reason()).isEqualTo("FIRST_MAKING");
        assertThat(asNew.methodCode()).isEqualTo(METHOD);
        assertThat(asNew.makings()).containsExactly(new PlateWork.Making(whole, "NEW_DESIGN", 4, PRICE,
                new BigDecimal("1600000")));
        Quotes.PlateFeeCheck onQuote = plateFee(drawnQuotes.create(sales, customerId, draft(first.sku())));
        assertThat(onQuote.methodName()).isEqualTo(asNew.methodName());
        assertThat(onQuote.totalPlates()).isEqualTo(asNew.totalPlates());
        assertThat(onQuote.makings()).isEqualTo(asNew.makings());

        CustomerSkuRows.Issued kept = parent();
        tx.executeWithoutResult(s -> PlateSetRows.usable(jdbc, kept.id()));
        PlateWork reused = askedOf(drawnQuotes.costedRequest(customerId, draft(kept.sku())));
        assertThat(reused.decision()).isEqualTo("REFUSED");
        assertThat(reused.makings()).isEmpty();

        CustomerSkuRows.Issued revision = RevisionSkus.revise(jdbc, tx, entityManager, customerId, kept, 4);
        UUID base = jdbc.queryForObject("""
                SELECT s.id FROM ordering.plate_set s JOIN ordering.plate_set_sku p ON p.plate_set_id = s.id
                 WHERE p.sku = ? AND s.status = 'IN_USE'""", UUID.class, kept.sku());
        UUID partial = approve(revision, kept.snapshotId(), PlateSets.Choice.PARTIAL, 1);
        assertThat(partial).isNotEqualTo(base);
        PlateWork inPart = askedOf(drawnQuotes.costedRequest(customerId, draft(revision.sku())));
        assertThat(inPart.totalPlates()).isEqualTo(4);
        assertThat(inPart.makings()).containsExactly(new PlateWork.Making(partial, "PARTIAL", 1, PRICE, PRICE));

        clear();
        CustomerSkuRows.Issued unpriced = issued();
        approveNew(unpriced);
        PlateWork waiting = askedOf(drawnQuotes.costedRequest(customerId, draft(unpriced.sku())));
        assertThat(waiting.reason()).isEqualTo("PLATE_COST_MISSING");
        assertThat(waiting.makings()).singleElement().satisfies(m -> {
            assertThat(m.plateCount()).isEqualTo(4);
            assertThat(m.unitPrice()).isNull();
            assertThat(m.amount()).isNull();
        });
    }
}
