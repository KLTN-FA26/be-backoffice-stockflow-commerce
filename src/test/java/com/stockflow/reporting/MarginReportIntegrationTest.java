package com.stockflow.reporting;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.QuoteMargins;
import com.stockflow.order.api.QuoteMargins.Basis;
import com.stockflow.order.api.QuoteMargins.Figures;
import com.stockflow.order.api.QuoteMargins.Line;
import com.stockflow.order.api.QuoteMargins.Row;
import com.stockflow.order.api.QuoteMargins.Tier;
import com.stockflow.order.api.QuoteMargins.Zone;
import com.stockflow.order.internal.service.QuoteSupplementService;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.reporting.internal.service.MarginReportService;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.ProductionReceiptTest;
import com.stockflow.support.ProductionReceivables;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B3.3, the margin report (THIET-KE k.7), over quotes made through the real flow against a real PostgreSQL. Every
 * figure below is worked out by hand from the prices typed and the costs entered (cost x units, price x units; the
 * margin percent ON COST, (price - cost) x 100 / cost, to two decimals half up, of the sums - the base of the policy's
 * minimum and target, QUYET-DINH-16-12 C2), never by calling the code under test.
 *
 * <p>The world (one per test, a salesperson of its own so other tests' quotes never match):</p>
 * <ul>
 *   <li>SKU A, 10 a carton, cost 1 000 from 1 carton and 800 from 5; SKU B, 12 a carton, cost 500, print product type
 *   CUP_KRAFT; both 20 % / 50 % (floor = ceil(cost x 1.2), suggested >= cost x 1.5).</li>
 *   <li>Q1: A 6 cartons at 2 000 from 1 / 1 000 from 5 (sold at the second: 1 000 vs cost 800, floor 960 - DISCRETION),
 *   B 2 cartons at 1 000 (cost 500: AT_OR_ABOVE_SUGGESTED). Revenue 60 000 + 24 000 = 84 000, cost 48 000 + 12 000 =
 *   60 000, margin 24 000, 40.00 %. Accepted and converted: order O1, the same figures.</li>
 *   <li>Q2: A 3 cartons at 1 100 (cost 1 000, floor 1 200: BELOW_FLOOR), approved "Khach quen". 33 000 / 30 000 /
 *   3 000 / 10.00 %.</li>
 *   <li>Q3: B 4 cartons at 450 (cost 500: BELOW_COST), approved "Thanh ly hang ton". 21 600 / 24 000 / -2 400 /
 *   -10.00 %.</li>
 *   <li>Q4: another customer of another salesperson, SKU D 10 a carton at 1 500 for 1 carton (cost 1 000): 15 000 /
 *   10 000 / 5 000 / 50.00 %.</li>
 * </ul>
 */
@ProductionReceiptTest
class MarginReportIntegrationTest {

    @Autowired ApplicationContext context;
    @Autowired QuoteMargins margins;
    @Autowired MarginReportService reports;
    @Autowired QuoteSupplementService supplements;
    @Autowired Quotes quotes;
    @Autowired IdentityService identity;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired ProductionReceivables receivables;

    private MarginQuotes world;
    private MarginQuotes.Customer c1;
    private MarginQuotes.Customer c2;
    private CustomerSkuRows.Issued a;
    private CustomerSkuRows.Issued b;
    private UUID kraft;
    private Quotes.QuoteView q1;
    private Quotes.QuoteView q2;
    private Quotes.QuoteView q3;
    private Quotes.QuoteView q4;
    private UUID o1;
    private LocalDate today;

    @BeforeEach
    void setUp() {
        world = new MarginQuotes(context);
        c1 = world.customer(world.staff(Role.SALES_STAFF), "Cong ty Bien Mot");
        c2 = world.customer(world.staff(Role.SALES_STAFF), "Cong ty Bien Hai");
        a = world.sku(c1, 10, new long[][] {{1, 1000}, {5, 800}});
        b = world.sku(c1, 12, new long[][] {{1, 500}});
        kraft = world.typed(b, "CUP_KRAFT");
        CustomerSkuRows.Issued d = world.sku(c2, 10, new long[][] {{1, 1000}});

        q1 = world.sent(c1, MarginQuotes.line(a.sku(), 6, new long[][] {{1, 2000}, {5, 1000}}),
                MarginQuotes.line(b.sku(), 2, new long[][] {{1, 1000}}));
        q2 = world.approved(c1, "Khach quen", MarginQuotes.line(a.sku(), 3, new long[][] {{1, 1100}}));
        q3 = world.approved(c1, "Thanh ly hang ton", MarginQuotes.line(b.sku(), 4, new long[][] {{1, 450}}));
        o1 = world.converted(c1, q1);
        q4 = world.sent(c2, MarginQuotes.line(d.sku(), 1, new long[][] {{1, 1500}}));
        today = LocalDate.now(BusinessCalendar.ZONE);
    }

    private QuoteMargins.Filter quotesOf(MarginQuotes.Customer customer) {
        return new QuoteMargins.Filter(Basis.QUOTES, today, today, customer.sales().userId(), null, null, null, false);
    }

    private static List<String> numbers(List<Row> rows) {
        return rows.stream().map(Row::quoteNumber).toList();
    }

    private static void money(BigDecimal actual, long expected) {
        assertThat(actual).isEqualByComparingTo(BigDecimal.valueOf(expected));
    }

    private static void figures(Figures f, long rows, long lines, long revenue, long cost, long margin,
                                String percent) {
        assertThat(f.rows()).as("rows").isEqualTo(rows);
        assertThat(f.lines()).as("lines").isEqualTo(lines);
        money(f.revenue(), revenue);
        money(f.cost(), cost);
        money(f.marginAmount(), margin);
        if (percent == null) {
            assertThat(f.marginOnCostPercent()).isNull();
        } else {
            assertThat(f.marginOnCostPercent()).isEqualByComparingTo(percent);
        }
    }

    @Test
    @DisplayName("Quotes: each line at the break its cartons fall in, every break with its band and margin, worked out "
            + "by hand; the approver and the reason of a price below the floor or the cost")
    void quotesFigures() {
        PageResponse<Row> page = margins.page(quotesOf(c1), 0, 20);

        assertThat(page.totalElements()).isEqualTo(3);
        assertThat(numbers(page.items())).as("the last sent first")
                .containsExactly(q3.quoteNumber(), q2.quoteNumber(), q1.quoteNumber());
        Row first = page.items().get(2);
        assertThat(first.rowId()).isEqualTo(q1.id());
        assertThat(first.kind()).isEqualTo(QuoteMargins.RowKind.STANDARD);
        assertThat(first.rowAt()).isEqualTo(first.sentAt());
        assertThat(first.customerId()).isEqualTo(c1.id());
        assertThat(first.salesUserId()).isEqualTo(c1.sales().userId());
        assertThat(first.quoteStatus()).isEqualTo("CONVERTED");
        assertThat(first.orderId()).isEqualTo(o1);
        assertThat(first.plateCostBorneByCompany()).as("quotes basis: not worked out").isNull();
        assertThat(first.reviews()).isEmpty();
        figures(first.totals(), 1, 2, 84_000, 60_000, 24_000, "40.00");

        Line lineA = first.lines().get(0);
        assertThat(lineA.sku()).isEqualTo(a.sku());
        assertThat(lineA.cartons()).isEqualTo(6);
        assertThat(lineA.units()).isEqualTo(60);
        money(lineA.unitPrice(), 1000);
        money(lineA.unitCost(), 800);
        assertThat(lineA.zone()).isEqualTo(Zone.DISCRETION);
        assertThat(lineA.reversal()).isFalse();
        figures(lineA.figures(), 1, 1, 60_000, 48_000, 12_000, "25.00");
        assertThat(lineA.tiers()).extracting(Tier::minCartons).containsExactly(1, 5);
        Tier fromOne = lineA.tiers().get(0);
        assertThat(fromOne.applied()).isFalse();
        money(fromOne.unitPrice(), 2000);
        money(fromOne.unitCost(), 1000);
        money(fromOne.floorUnitPrice(), 1200);
        money(fromOne.marginAmount(), 1000);
        assertThat(fromOne.marginOnCostPercent()).isEqualByComparingTo("100.00");
        assertThat(fromOne.zone()).isEqualTo(Zone.AT_OR_ABOVE_SUGGESTED);
        assertThat(fromOne.minMarkupPercent()).isEqualByComparingTo("20");
        assertThat(fromOne.targetMarkupPercent()).isEqualByComparingTo("50");
        assertThat(fromOne.layer()).isEqualTo("SKU");
        assertThat(fromOne.approval()).isNull();
        Tier fromFive = lineA.tiers().get(1);
        assertThat(fromFive.applied()).isTrue();
        money(fromFive.unitCost(), 800);
        money(fromFive.floorUnitPrice(), 960);
        money(fromFive.marginAmount(), 200);
        assertThat(fromFive.marginOnCostPercent()).as("960 = the floor would read 20.00, the minimum")
                .isEqualByComparingTo("25.00");
        assertThat(fromFive.zone()).isEqualTo(Zone.DISCRETION);

        Line lineB = first.lines().get(1);
        assertThat(lineB.printProductTypeId()).as("the type banded with").isEqualTo(kraft);
        assertThat(lineB.zone()).isEqualTo(Zone.AT_OR_ABOVE_SUGGESTED);
        figures(lineB.figures(), 1, 1, 24_000, 12_000, 12_000, "100.00");

        Row second = page.items().get(1);
        figures(second.totals(), 1, 1, 33_000, 30_000, 3_000, "10.00");
        Tier belowFloor = second.lines().getFirst().tiers().getFirst();
        assertThat(belowFloor.zone()).isEqualTo(Zone.BELOW_FLOOR);
        assertThat(belowFloor.approval().approvedBy()).isEqualTo(world.manager.userId());
        assertThat(belowFloor.approval().reason()).isEqualTo("Khach quen");
        assertThat(belowFloor.approval().approvedAt()).isNotNull();
        assertThat(second.belowCost()).isFalse();

        Row third = page.items().get(0);
        figures(third.totals(), 1, 1, 21_600, 24_000, -2_400, "-10.00");
        assertThat(third.belowCost()).isTrue();
        Tier belowCost = third.lines().getFirst().tiers().getFirst();
        assertThat(belowCost.zone()).isEqualTo(Zone.BELOW_COST);
        money(belowCost.marginAmount(), -50);
        assertThat(belowCost.marginOnCostPercent()).isEqualByComparingTo("-10.00");
        assertThat(belowCost.approval().approvedBy()).isEqualTo(world.manager.userId());
        assertThat(belowCost.approval().reason()).isEqualTo("Thanh ly hang ton");
        assertThat(third.reviews()).singleElement().satisfies(r -> {
            assertThat(r.outcome()).isEqualTo("APPROVED");
            assertThat(r.belowCost()).isTrue();
            assertThat(r.submittedBy()).isEqualTo(c1.sales().userId());
            assertThat(r.decidedBy()).isEqualTo(world.manager.userId());
            assertThat(r.reason()).isEqualTo("Thanh ly hang ton");
        });
    }

    @Test
    @DisplayName("The summary is the rows added up: by zone, by salesperson, by print product type, the breaks by zone")
    void summaryIsTheSumOfTheRows() {
        QuoteMargins.Summary summary = margins.summary(quotesOf(c1));

        // 84 000 + 33 000 + 21 600 = 138 600; 60 000 + 30 000 + 24 000 = 114 000; 24 600 / 114 000 = 21.579 %:
        // total margin over total cost, not the rows' percents averaged (40, 10, -10 -> 13.33).
        figures(summary.total(), 3, 4, 138_600, 114_000, 24_600, "21.58");
        Figures summed = margins.page(quotesOf(c1), 0, 20).items().stream().map(Row::totals)
                .reduce(Figures.NONE, Figures::plus);
        assertThat(summed).isEqualTo(summary.total());
        figures(summary.byZone().get(Zone.DISCRETION), 1, 1, 60_000, 48_000, 12_000, "25.00");
        figures(summary.byZone().get(Zone.AT_OR_ABOVE_SUGGESTED), 1, 1, 24_000, 12_000, 12_000, "100.00");
        figures(summary.byZone().get(Zone.BELOW_FLOOR), 1, 1, 33_000, 30_000, 3_000, "10.00");
        figures(summary.byZone().get(Zone.BELOW_COST), 1, 1, 21_600, 24_000, -2_400, "-10.00");
        // The breaks shown: Q1 A from 1 and B (AT_OR_ABOVE), Q1 A from 5 (DISCRETION), Q2, Q3.
        assertThat(summary.tiersByZone().get(Zone.AT_OR_ABOVE_SUGGESTED).lines()).isEqualTo(2);
        assertThat(summary.tiersByZone().get(Zone.AT_OR_ABOVE_SUGGESTED).rows()).isEqualTo(1);
        assertThat(summary.tiersByZone().get(Zone.DISCRETION).lines()).isEqualTo(1);
        assertThat(summary.tiersByZone().get(Zone.BELOW_FLOOR).lines()).isEqualTo(1);
        assertThat(summary.tiersByZone().get(Zone.BELOW_COST).lines()).isEqualTo(1);
        assertThat(summary.bySalesUser()).containsOnlyKeys(c1.sales().userId());
        assertThat(summary.bySalesUser().get(c1.sales().userId())).isEqualTo(summary.total());
        // B on Q1 and Q3: 24 000 + 21 600 = 45 600, 12 000 + 24 000 = 36 000.
        figures(summary.byProductType().get(kraft), 2, 2, 45_600, 36_000, 9_600, "26.67");
        Figures others = summary.byProductType().entrySet().stream().filter(e -> !kraft.equals(e.getKey()))
                .map(java.util.Map.Entry::getValue).reduce(Figures.NONE, Figures::plus);
        assertThat(others.revenue()).isEqualByComparingTo("93000");
        assertThat(summary.plateCostBorneByCompany()).isNull();
    }

    @Test
    @DisplayName("Orders: the conversion, at the accepted prices; no plate row while the company bore no plate")
    void ordersFigures() {
        QuoteMargins.Filter orders = new QuoteMargins.Filter(Basis.ORDERS, today, today, c1.sales().userId(), null,
                null, null, false);

        PageResponse<Row> page = margins.page(orders, 0, 20);

        assertThat(page.items()).singleElement().satisfies(row -> {
            assertThat(row.rowId()).isEqualTo(q1.id());
            assertThat(row.kind()).isEqualTo(QuoteMargins.RowKind.STANDARD);
            assertThat(row.orderId()).isEqualTo(o1);
            assertThat(row.quoteId()).isEqualTo(q1.id());
            assertThat(row.orderNumber()).isNotBlank();
            assertThat(row.convertedAt()).isNotNull();
            assertThat(row.rowAt()).as("dated by its conversion").isEqualTo(row.convertedAt());
            figures(row.totals(), 1, 2, 84_000, 60_000, 24_000, "40.00");
            assertThat(row.lines()).allSatisfy(l -> assertThat(l.tiers()).as("the break sold only").hasSize(1));
            assertThat(row.lines().getFirst().tiers().getFirst().minCartons()).isEqualTo(5);
            assertThat(row.plateSetId()).isNull();
            assertThat(row.plateCostBorneByCompany()).isNull();
        });
        QuoteMargins.Summary summary = margins.summary(orders);
        figures(summary.total(), 1, 2, 84_000, 60_000, 24_000, "40.00");
        money(summary.plateCostBorneByCompany(), 0);
    }

    @Test
    @DisplayName("Every filter alone and combined: salesperson, customer, print product type, zone, below cost, period")
    void filters() {
        UUID s1 = c1.sales().userId();
        UUID s2 = c2.sales().userId();
        assertThat(numbers(page(new QuoteMargins.Filter(Basis.QUOTES, today, today, s2, null, null, null, false))))
                .containsExactly(q4.quoteNumber());
        assertThat(numbers(page(new QuoteMargins.Filter(Basis.QUOTES, today, today, null, c2.id(), null, null,
                false)))).containsExactly(q4.quoteNumber());
        assertThat(numbers(page(new QuoteMargins.Filter(Basis.QUOTES, today, today, null, c1.id(), null, null,
                false)))).containsExactly(q3.quoteNumber(), q2.quoteNumber(), q1.quoteNumber());
        assertThat(page(new QuoteMargins.Filter(Basis.QUOTES, today, today, s1, c2.id(), null, null, false)))
                .as("salesperson and customer combined").isEmpty();

        List<Row> typed = page(new QuoteMargins.Filter(Basis.QUOTES, today, today, null, c1.id(), kraft, null,
                false));
        assertThat(numbers(typed)).containsExactly(q3.quoteNumber(), q1.quoteNumber());
        assertThat(typed.get(1).lines()).as("only the lines of the type").extracting(Line::sku)
                .containsExactly(b.sku());

        assertThat(numbers(page(new QuoteMargins.Filter(Basis.QUOTES, today, today, s1, null, null,
                Zone.BELOW_FLOOR, false)))).containsExactly(q2.quoteNumber());
        assertThat(numbers(page(new QuoteMargins.Filter(Basis.QUOTES, today, today, s1, null, null,
                Zone.DISCRETION, false)))).containsExactly(q1.quoteNumber());
        assertThat(numbers(page(new QuoteMargins.Filter(Basis.QUOTES, today, today, s1, null, null, null, true))))
                .containsExactly(q3.quoteNumber());
        assertThat(numbers(page(new QuoteMargins.Filter(Basis.QUOTES, today, today, null, c1.id(), kraft, null,
                true)))).as("type, customer and below cost").containsExactly(q3.quoteNumber());
        assertThat(page(new QuoteMargins.Filter(Basis.QUOTES, today, today, s1, null, null, Zone.DISCRETION, true)))
                .as("zone and below cost combined").isEmpty();
        assertThat(page(new QuoteMargins.Filter(Basis.QUOTES, today.minusDays(3), today.minusDays(1), s1, null, null,
                null, false))).as("a period before the sends").isEmpty();
        assertThat(page(new QuoteMargins.Filter(Basis.ORDERS, today, today, s1, null, null, Zone.BELOW_COST,
                false))).as("the order sold nothing below cost").isEmpty();
        assertThat(page(new QuoteMargins.Filter(Basis.ORDERS, today, today, s1, null, kraft, null, false)))
                .singleElement().satisfies(row -> assertThat(row.lines()).extracting(Line::sku)
                        .containsExactly(b.sku()));
        QuoteMargins.Summary typedSummary = margins.summary(new QuoteMargins.Filter(Basis.QUOTES, today, today, s1,
                null, kraft, null, true));
        figures(typedSummary.total(), 1, 1, 21_600, 24_000, -2_400, "-10.00");
    }

    private List<Row> page(QuoteMargins.Filter filter) {
        return margins.page(filter, 0, 50).items();
    }

    @Test
    @DisplayName("Paging is stable: one row a page in the list's order, the total on every page, past the end too")
    void paging() {
        List<String> walked = new java.util.ArrayList<>();
        for (int p = 0; p < 3; p++) {
            PageResponse<Row> page = margins.page(quotesOf(c1), p, 1);
            assertThat(page.totalElements()).isEqualTo(3);
            assertThat(page.items()).hasSize(1);
            assertThat(page.items().getFirst().lines()).as("a row comes whole").isNotEmpty();
            walked.add(page.items().getFirst().quoteNumber());
        }
        assertThat(walked).containsExactly(q3.quoteNumber(), q2.quoteNumber(), q1.quoteNumber());
        PageResponse<Row> past = margins.page(quotesOf(c1), 3, 1);
        assertThat(past.items()).isEmpty();
        assertThat(past.totalElements()).isEqualTo(3);
        PageResponse<Row> two = margins.page(quotesOf(c1), 0, 2);
        assertThat(numbers(two.items())).containsExactly(q3.quoteNumber(), q2.quoteNumber());
        assertThat(two.items().get(1).lines()).as("the lines of the last row of a page are all there").hasSize(1);
        assertThat(margins.page(quotesOf(c1), 0, 1).items().getFirst().lines().getFirst().tiers()).hasSize(1);
        assertThat(margins.all(quotesOf(c1), 2)).extracting(Row::quoteNumber)
                .containsExactly(q3.quoteNumber(), q2.quoteNumber());
    }

    @Test
    @DisplayName("BR-Q12: a new cost and a new margin policy after the send move no figure, on either basis")
    void theSnapshotDoesNotMove() {
        QuoteMargins.Filter orders = new QuoteMargins.Filter(Basis.ORDERS, today, today, c1.sales().userId(), null,
                null, null, false);
        List<Row> quotesBefore = margins.page(quotesOf(c1), 0, 20).items();
        List<Row> ordersBefore = margins.page(orders, 0, 20).items();
        QuoteMargins.Summary summaryBefore = margins.summary(quotesOf(c1));

        UUID dearer = world.cost(a.sku(), new long[][] {{1, 5000}});
        world.policy(dearer, new BigDecimal("200"), new BigDecimal("300"));
        world.cost(b.sku(), new long[][] {{1, 4000}});
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.sku_cost_sheet WHERE sku IN (?, ?) "
                + "AND status = 'ACTIVE' AND id <> ?", Long.class, a.sku(), b.sku(), dearer)).isEqualTo(1);

        assertThat(margins.page(quotesOf(c1), 0, 20).items()).isEqualTo(quotesBefore);
        assertThat(margins.page(orders, 0, 20).items()).isEqualTo(ordersBefore);
        assertThat(margins.summary(quotesOf(c1))).isEqualTo(summaryBefore);
        figures(summaryBefore.total(), 3, 4, 138_600, 114_000, 24_600, "21.58");
    }

    /** Q1's order amended: A changed to 8 cartons at 1 500 (one break), B removed; accepted and converted. */
    private Quotes.QuoteView supplemented() {
        return supplemented(8, List.of(new Quotes.Tier(1, new BigDecimal("1500"))));
    }

    /** Q1's order amended: A changed to {@code cartons} at {@code tiers}, B removed; accepted and converted. */
    private Quotes.QuoteView supplemented(int cartons, List<Quotes.Tier> tiers) {
        UUID orderLineA = jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ? AND sku = ?",
                UUID.class, o1, a.sku());
        UUID orderLineB = jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ? AND sku = ?",
                UUID.class, o1, b.sku());
        Quotes.QuoteView opened = supplements.open(c1.sales(), q1.id(), UUID.randomUUID(), null);
        Quotes.QuoteView edited = quotes.edit(c1.sales(), opened.id(), opened.version(), new Quotes.Draft(
                opened.validUntil(), opened.terms(), List.of(new Quotes.Line(a.sku(), cartons,
                tiers, false, null, BigDecimal.ZERO, null, orderLineA)),
                null, List.of(), null, null, null, null, DemoData.WAREHOUSE_HCM, List.of(orderLineB)));
        world.acceptedAsSent(c1, edited);
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.quote WHERE id = ?", String.class, edited.id()))
                .isEqualTo("CONVERTED");
        return edited;
    }

    /**
     * The supplement's row: A 8 x 10 at 1 500 - its only break, from 1 carton, read at the 8 cartons it is charged at
     * (SOAT-CODE-6 #3, V20270420002150), so at A's cost break from 5: cost 800 - = +120 000 / +64 000; Q1's A taken
     * back, 6 x 10 at 1 000 (cost 800) = -60 000 / -48 000; Q1's B taken back, 2 x 12 at 1 000 (cost 500) = -24 000 /
     * -12 000. Row: 36 000 / 4 000 / 32 000, 800.00 % on cost.
     */
    private void supplementRow(Row row, Quotes.QuoteView supplement) {
        assertThat(row.kind()).isEqualTo(QuoteMargins.RowKind.SUPPLEMENT);
        assertThat(row.rowId()).isEqualTo(supplement.id());
        assertThat(row.quoteNumber()).isEqualTo(supplement.quoteNumber());
        assertThat(row.orderId()).isEqualTo(o1);
        assertThat(row.lines()).extracting(Line::reversal).containsExactly(false, true, true);
        Line changed = row.lines().get(0);
        assertThat(changed.role()).isEqualTo("CHANGE");
        assertThat(changed.cartons()).isEqualTo(8);
        money(changed.unitPrice(), 1500);
        money(changed.unitCost(), 800);
        figures(changed.figures(), 1, 1, 120_000, 64_000, 56_000, "87.50");
        Line backA = row.lines().get(1);
        assertThat(backA.quoteNumber()).as("the line taken back is Q1's").isEqualTo(q1.quoteNumber());
        assertThat(backA.sku()).isEqualTo(a.sku());
        assertThat(backA.cartons()).isEqualTo(6);
        assertThat(backA.tiers()).singleElement().satisfies(t -> {
            assertThat(t.minCartons()).isEqualTo(5);
            assertThat(t.approval()).isNull();
        });
        figures(backA.figures(), 1, 1, -60_000, -48_000, -12_000, "25.00");
        Line backB = row.lines().get(2);
        assertThat(backB.sku()).isEqualTo(b.sku());
        figures(backB.figures(), 1, 1, -24_000, -12_000, -12_000, "100.00");
        figures(row.totals(), 1, 3, 36_000, 4_000, 32_000, "800.00");
        assertThat(row.belowCost()).isFalse();
    }

    @Test
    @DisplayName("Orders: a supplement is a row of its own, dated by its conversion: its lines plus the lines it takes "
            + "back, so the order's own row never moves and the two rows add up to the deal in force, each SKU once")
    void aSupplementOnTheOrdersBasis() throws Exception {
        QuoteMargins.Filter orders = new QuoteMargins.Filter(Basis.ORDERS, today, today, c1.sales().userId(), null,
                null, null, false);
        Row before = margins.page(orders, 0, 20).items().getFirst();

        Quotes.QuoteView supplement = supplemented();
        PageResponse<Row> page = margins.page(orders, 0, 20);

        assertThat(page.totalElements()).isEqualTo(2);
        supplementRow(page.items().get(0), supplement);
        assertThat(page.items().get(0).rowAt()).isEqualTo(page.items().get(0).convertedAt());
        Row order = page.items().get(1);
        assertThat(order.rowId()).isEqualTo(q1.id());
        assertThat(order.lines()).as("the conversion's row is as it was: a past period does not move")
                .isEqualTo(before.lines());
        assertThat(order.rowAt()).isEqualTo(before.rowAt());
        // 84 000 + 36 000 = 120 000 = A 8 x 10 x 1 500, the only SKU the order still carries; 64 000 = 8 x 10 x 800.
        QuoteMargins.Summary summary = margins.summary(orders);
        figures(summary.total(), 2, 5, 120_000, 64_000, 56_000, "87.50");
        assertThat(page.items().stream().map(Row::totals).reduce(Figures.NONE, Figures::plus))
                .isEqualTo(summary.total());
        // B: +24 000 on the order's row, -24 000 on the supplement's: counted once in the period, at nothing in force.
        Figures typeB = summary.byProductType().get(kraft);
        money(typeB.revenue(), 0);
        money(typeB.cost(), 0);
        assertThat(summary.tiersByZone().values().stream().mapToLong(Figures::lines).sum())
                .as("the breaks sold, reversals left out").isEqualTo(3);

        var file = reports.export(new MarginReportService.Query(Basis.ORDERS, today, today, c1.sales().userId(),
                null, null, null, false));
        try (XSSFWorkbook book = new XSSFWorkbook(new ByteArrayInputStream(file.content()))) {
            Sheet lines = book.getSheetAt(0);
            int header = 4;
            assertThat(lines.getLastRowNum()).as("3 + 2 lines and the total").isEqualTo(header + 6);
            int noteColumn = 6;
            int revenueColumn = 14;
            assertThat(lines.getRow(header + 1).getCell(noteColumn)).as("no note on a line of its own").isNull();
            assertThat(lines.getRow(header + 2).getCell(noteColumn).getStringCellValue()).as("a reversal says so")
                    .isNotBlank();
            assertThat(lines.getRow(header + 2).getCell(revenueColumn).getNumericCellValue()).isEqualTo(-60_000d);
            assertThat(lines.getRow(header + 6).getCell(revenueColumn).getNumericCellValue()).isEqualTo(120_000d);
        }
    }

    @Test
    @DisplayName("Quotes: a supplement sent is a row of its own the same way; with the quote it amends, each SKU once")
    void aSupplementOnTheQuotesBasis() {
        Quotes.QuoteView supplement = supplemented();

        PageResponse<Row> page = margins.page(quotesOf(c1), 0, 20);

        assertThat(numbers(page.items())).containsExactly(supplement.quoteNumber(), q3.quoteNumber(),
                q2.quoteNumber(), q1.quoteNumber());
        Row row = page.items().getFirst();
        supplementRow(row, supplement);
        assertThat(row.rowAt()).as("dated by its send").isEqualTo(row.sentAt());
        Row base = page.items().get(3);
        figures(base.totals().plus(row.totals()), 2, 5, 120_000, 64_000, 56_000, "87.50");
    }

    @Test
    @DisplayName("Charged break: a supplement that takes the SKU over a break is read at the break it is charged at, "
            + "with that break's cost read at the SKU's cartons - and a quote never holds a SKU on two lines")
    void aSupplementOverABreakIsReadAtTheChargedBreak() {
        // A to 12 cartons at 2 000 from 1 / 1 000 from 10. The customer is charged the break 12 cartons fall in, from
        // 10 (Quote.accept, QuoteLine.priceFor), and its band was read at those 12 cartons (V20270420002150): A's cost
        // break from 5, 800 (floor 960, suggested 1 200: DISCRETION). The break from 1 is read at its own first carton:
        // cost 1 000, floor 1 200, 2 000 >= 1 500: AT_OR_ABOVE_SUGGESTED, offered, not charged.
        Quotes.QuoteView supplement = supplemented(12, List.of(new Quotes.Tier(1, new BigDecimal("2000")),
                new Quotes.Tier(10, new BigDecimal("1000"))));

        Row quoted = margins.page(quotesOf(c1), 0, 20).items().getFirst();
        assertThat(quoted.rowId()).isEqualTo(supplement.id());
        Line offered = quoted.lines().getFirst();
        assertThat(offered.reversal()).isFalse();
        assertThat(offered.tiers()).extracting(Tier::minCartons, Tier::applied)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(1, false),
                        org.assertj.core.groups.Tuple.tuple(10, true));
        money(offered.tiers().get(0).unitCost(), 1000);
        assertThat(offered.tiers().get(0).zone()).isEqualTo(Zone.AT_OR_ABOVE_SUGGESTED);
        money(offered.tiers().get(1).unitCost(), 800);
        money(offered.tiers().get(1).floorUnitPrice(), 960);
        assertThat(offered.zone()).isEqualTo(Zone.DISCRETION);
        money(offered.unitPrice(), 1000);
        money(offered.unitCost(), 800);
        // 12 x 10 x 1 000 = 120 000; x 800 = 96 000; 24 000 / 96 000 = 25.00 %.
        figures(offered.figures(), 1, 1, 120_000, 96_000, 24_000, "25.00");

        QuoteMargins.Filter orders = new QuoteMargins.Filter(Basis.ORDERS, today, today, c1.sales().userId(), null,
                null, null, false);
        Row sold = margins.page(orders, 0, 20).items().getFirst();
        Line charged = sold.lines().getFirst();
        assertThat(charged.tiers()).as("the break charged only").singleElement()
                .satisfies(t -> assertThat(t.minCartons()).isEqualTo(10));
        money(charged.unitPrice(), 1000);
        figures(charged.figures(), 1, 1, 120_000, 96_000, 24_000, "25.00");
        // The row: +120 000 / +96 000, Q1's A taken back -60 000 / -48 000, Q1's B -24 000 / -12 000 = 36 000 / 36 000.
        figures(sold.totals(), 1, 3, 36_000, 36_000, 0, "0.00");
        // With the order's own row: A 12 x 10 at 1 000 against 800, the deal in force. 24 000 / 96 000 = 25.00 %.
        figures(margins.summary(orders).total(), 2, 5, 120_000, 96_000, 24_000, "25.00");

        // Why a line's cartons are its SKU's cartons: one line per SKU per quote (14 BR-22, Quote; and in the database
        // uk_quote_line_customer_sku), so the break the report picks by the line is the one charged by the SKU.
        // Triggers off for the statement (as CustomerHistoryIntegrationTest does): only the unique index answers.
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("""
                INSERT INTO ordering.quote_line
                SELECT (jsonb_populate_record(NULL::ordering.quote_line, to_jsonb(l) || jsonb_build_object(
                           'id', ?::uuid, 'line_no', l.line_no + 50))).*
                  FROM ordering.quote_line l WHERE l.quote_id = ? AND l.sku = ?""", Identifiers.newId(),
                    supplement.id(), a.sku());
        })).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uk_quote_line_customer_sku");
    }

    @Test
    @DisplayName("Orders: the approval of a price below the floor is shown on the conversion of that quote")
    void anApprovalOnTheOrdersBasis() {
        UUID o2 = world.converted(c1, q2);

        List<Row> rows = margins.page(new QuoteMargins.Filter(Basis.ORDERS, today, today, c1.sales().userId(), null,
                null, Zone.BELOW_FLOOR, false), 0, 20).items();

        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row.rowId()).isEqualTo(q2.id());
            assertThat(row.orderId()).isEqualTo(o2);
            figures(row.totals(), 1, 1, 33_000, 30_000, 3_000, "10.00");
            Tier sold = row.lines().getFirst().tiers().getFirst();
            assertThat(sold.zone()).isEqualTo(Zone.BELOW_FLOOR);
            assertThat(sold.approval().approvedBy()).isEqualTo(world.manager.userId());
            assertThat(sold.approval().reason()).isEqualTo("Khach quen");
            assertThat(row.reviews()).singleElement().satisfies(r -> assertThat(r.outcome()).isEqualTo("APPROVED"));
        });
    }

    @Test
    @DisplayName("A quote taken back after sending is a draft again with its bands cleared: it leaves the report, and "
            + "comes back with its new bands only when sent again")
    void aQuoteTakenBackLeaves() {
        Quotes.QuoteView q5 = world.sent(c1, MarginQuotes.line(a.sku(), 2, new long[][] {{1, 1500}}));
        assertThat(numbers(margins.page(quotesOf(c1), 0, 20).items())).contains(q5.quoteNumber());

        Quotes.QuoteView back = quotes.withdraw(c1.sales(), q5.id(), q5.version(), "Khach doi so luong");

        assertThat(back.status().name()).isEqualTo("DRAFT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.quote_price_tier t JOIN ordering.quote_line l "
                + "ON l.id = t.quote_line_id WHERE l.quote_id = ? AND t.band_snapshot_at IS NOT NULL", Long.class,
                q5.id())).as("the snapshot is cleared, not kept").isZero();
        assertThat(numbers(margins.page(quotesOf(c1), 0, 20).items()))
                .containsExactly(q3.quoteNumber(), q2.quoteNumber(), q1.quoteNumber());
        figures(margins.summary(quotesOf(c1)).total(), 3, 4, 138_600, 114_000, 24_600, "21.58");

        Quotes.QuoteView again = world.acceptedAsSent(c1, quotes.get(c1.sales(), q5.id()));
        assertThat(margins.page(quotesOf(c1), 0, 20).items()).filteredOn(r -> r.rowId().equals(q5.id()))
                .singleElement().satisfies(r -> {
                    assertThat(r.revision()).isEqualTo(again.revision());
                    // 1 500 x 20 = 30 000 against 1 000 x 20 = 20 000: 50.00 %.
                    figures(r.totals(), 1, 1, 30_000, 20_000, 10_000, "50.00");
                });
    }

    @Test
    @DisplayName("Orders: a plate set the company bears is a PLATE row dated by its making, with its cost; the summary "
            + "adds it up; another period, a zone or a customer's other filter leaves it out")
    void aPlateTheCompanyBore() {
        ProductionReceivables.Receivable made = receivables.sent(DemoData.WAREHOUSE_HCM, 4, 10);
        UUID customer = jdbc.queryForObject("SELECT customer_id FROM ordering.customer_order WHERE id = ?", UUID.class,
                made.salesOrderId());
        UUID producer = jdbc.queryForObject("SELECT producer_id FROM ordering.production_order WHERE id = ?",
                UUID.class, made.productionOrderId());
        UUID set = Identifiers.newId();
        UUID madeRow = Identifiers.newId();
        tx.executeWithoutResult(status -> {
            UUID base = jdbc.queryForObject("SELECT plate_set_id FROM ordering.plate_set_sku WHERE sku = ? LIMIT 1",
                    UUID.class, made.sku());
            // A remake the change of producer made necessary: the company bears it (ck_plate_set_company_borne).
            jdbc.update("""
                    INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause,
                                                    company_borne, based_on_set_id, status, entered_by, entered_at)
                    VALUES (?, 'FLEXO', 'REUSABLE', 4, 900000, 'REMAKE_PRODUCER', TRUE, ?, 'NOT_MADE', ?, NOW())""",
                    set, base, world.manager.userId());
            jdbc.update("""
                    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_after, changed_by, changed_at)
                    VALUES (?, ?, 'CREATED', 900000, ?, NOW())""", Identifiers.newId(), set, world.manager.userId());
            // Made by the production order, as PlateSetService.markMade writes it when it goes into production.
            jdbc.update("""
                    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, holder_after, production_order_id,
                                                           changed_by, changed_at)
                    VALUES (?, ?, 'MADE', ?, ?, NULL, NOW())""", madeRow, set, producer, made.productionOrderId());
            jdbc.update("UPDATE ordering.plate_set SET status = 'IN_USE', holder_producer_id = ?, made_on = ? "
                    + "WHERE id = ?", producer, today, set);
            jdbc.update("""
                    INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
                    SELECT ?, c.id, c.sku FROM product.customer_skus c WHERE c.sku = ?""", set, made.sku());
        });
        QuoteMargins.Filter ofCustomer = new QuoteMargins.Filter(Basis.ORDERS, today, today, null, customer, null,
                null, false);

        PageResponse<Row> page = margins.page(ofCustomer, 0, 20);

        assertThat(page.items()).singleElement().satisfies(row -> {
            assertThat(row.kind()).isEqualTo(QuoteMargins.RowKind.PLATE);
            assertThat(row.rowId()).isEqualTo(madeRow);
            assertThat(row.plateSetId()).isEqualTo(set);
            money(row.plateCostBorneByCompany(), 900_000);
            assertThat(row.orderId()).isEqualTo(made.salesOrderId());
            assertThat(row.customerId()).isEqualTo(customer);
            assertThat(row.lines()).isEmpty();
            assertThat(row.quoteId()).as("the order was not converted from a quote").isNull();
            figures(row.totals(), 0, 0, 0, 0, 0, null);
        });
        QuoteMargins.Summary summary = margins.summary(ofCustomer);
        money(summary.plateCostBorneByCompany(), 900_000);
        figures(summary.total(), 0, 0, 0, 0, 0, null);
        assertThat(margins.size(ofCustomer).plateRows()).isEqualTo(1);
        assertThat(page(new QuoteMargins.Filter(Basis.ORDERS, today.minusDays(3), today.minusDays(1), null, customer,
                null, null, false))).as("made today: not of an earlier period").isEmpty();
        assertThat(page(new QuoteMargins.Filter(Basis.ORDERS, today, today, null, customer, null, Zone.DISCRETION,
                false))).as("a plate has no price, so no zone").isEmpty();
        assertThat(page(new QuoteMargins.Filter(Basis.QUOTES, today, today, null, customer, null, null, false)))
                .as("not a quote").isEmpty();
        assertThat(margins.summary(new QuoteMargins.Filter(Basis.ORDERS, today, today, null, c1.id(), null, null,
                false)).plateCostBorneByCompany()).as("another customer's plates").isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("The service names who the ids are, and the export writes every line and the total")
    void namesAndExport() throws Exception {
        MarginReportService.Query query = new MarginReportService.Query(Basis.QUOTES, today, today,
                c1.sales().userId(), null, null, null, false);
        MarginReportService.RowsPage page = reports.rows(query, 0, 20);
        assertThat(page.names().customer(c1.id())).isEqualTo("Cong ty Bien Mot");
        assertThat(page.names().user(c1.sales().userId()))
                .isEqualTo(identity.displayNames(List.of(c1.sales().userId())).get(c1.sales().userId()));
        assertThat(page.names().user(world.manager.userId())).as("the approver").isNotNull();
        assertThat(page.names().type(kraft)).isNotBlank();
        assertThat(reports.rows(new MarginReportService.Query(Basis.QUOTES, null, null, c1.sales().userId(), null,
                null, null, false), 0, 20).period().to()).as("no period: the last 30 days to today").isEqualTo(today);

        var file = reports.export(query);
        try (XSSFWorkbook book = new XSSFWorkbook(new ByteArrayInputStream(file.content()))) {
            Sheet lines = book.getSheetAt(0);
            int header = 4;   // three title lines, a blank one, then the header
            // 4 lines + the total, after the title lines and the header.
            assertThat(lines.getLastRowNum()).isEqualTo(header + 5);
            int marginColumn = 16;
            assertThat(lines.getRow(header).getCell(marginColumn).getStringCellValue()).isNotBlank();
            assertThat(lines.getRow(header + 5).getCell(marginColumn).getNumericCellValue()).isEqualTo(24_600d);
            Sheet tiers = book.getSheetAt(1);
            assertThat(tiers.getLastRowNum()).as("5 breaks shown").isEqualTo(header + 5);
        }
    }
}
