package com.stockflow.reporting;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.domain.BusinessCalendar;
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
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B3.3, the margin report (THIET-KE k.7), over quotes made through the real flow against a real PostgreSQL. Every
 * figure below is worked out by hand from the prices typed and the costs entered (cost x units, price x units; the
 * margin percent (price - cost) x 100 / price to two decimals half up, from the sums), never by calling the code under
 * test.
 *
 * <p>The world (one per test, a salesperson of its own so other tests' quotes never match):</p>
 * <ul>
 *   <li>SKU A, 10 a carton, cost 1 000 from 1 carton and 800 from 5; SKU B, 12 a carton, cost 500, print product type
 *   CUP_KRAFT; both 20 % / 50 % (floor = ceil(cost x 1.2), suggested >= cost x 1.5).</li>
 *   <li>Q1: A 6 cartons at 2 000 from 1 / 1 000 from 5 (sold at the second: 1 000 vs cost 800, floor 960 - DISCRETION),
 *   B 2 cartons at 1 000 (cost 500: AT_OR_ABOVE_SUGGESTED). Revenue 60 000 + 24 000 = 84 000, cost 48 000 + 12 000 =
 *   60 000, margin 24 000, 28.57 %. Accepted and converted: order O1, the same figures.</li>
 *   <li>Q2: A 3 cartons at 1 100 (cost 1 000, floor 1 200: BELOW_FLOOR), approved "Khach quen". 33 000 / 30 000 /
 *   3 000 / 9.09 %.</li>
 *   <li>Q3: B 4 cartons at 450 (cost 500: BELOW_COST), approved "Thanh ly hang ton". 21 600 / 24 000 / -2 400 /
 *   -11.11 %.</li>
 *   <li>Q4: another customer of another salesperson, SKU D 10 a carton at 1 500 for 1 carton (cost 1 000): 15 000 /
 *   10 000 / 5 000 / 33.33 %.</li>
 * </ul>
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false"})
class MarginReportIntegrationTest {

    @Autowired ApplicationContext context;
    @Autowired QuoteMargins margins;
    @Autowired MarginReportService reports;
    @Autowired QuoteSupplementService supplements;
    @Autowired Quotes quotes;
    @Autowired IdentityService identity;
    @Autowired JdbcTemplate jdbc;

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
            assertThat(f.marginPercent()).isNull();
        } else {
            assertThat(f.marginPercent()).isEqualByComparingTo(percent);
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
        assertThat(first.customerId()).isEqualTo(c1.id());
        assertThat(first.salesUserId()).isEqualTo(c1.sales().userId());
        assertThat(first.quoteStatus()).isEqualTo("CONVERTED");
        assertThat(first.orderId()).isEqualTo(o1);
        assertThat(first.plateCostBorneByCompany()).as("quotes basis: not worked out").isNull();
        assertThat(first.reviews()).isEmpty();
        figures(first.totals(), 1, 2, 84_000, 60_000, 24_000, "28.57");

        Line lineA = first.lines().get(0);
        assertThat(lineA.sku()).isEqualTo(a.sku());
        assertThat(lineA.cartons()).isEqualTo(6);
        assertThat(lineA.units()).isEqualTo(60);
        money(lineA.unitPrice(), 1000);
        money(lineA.unitCost(), 800);
        assertThat(lineA.zone()).isEqualTo(Zone.DISCRETION);
        figures(lineA.figures(), 1, 1, 60_000, 48_000, 12_000, "20.00");
        assertThat(lineA.tiers()).extracting(Tier::minCartons).containsExactly(1, 5);
        Tier fromOne = lineA.tiers().get(0);
        assertThat(fromOne.applied()).isFalse();
        money(fromOne.unitPrice(), 2000);
        money(fromOne.unitCost(), 1000);
        money(fromOne.floorUnitPrice(), 1200);
        money(fromOne.marginAmount(), 1000);
        assertThat(fromOne.marginPercent()).isEqualByComparingTo("50.00");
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
        assertThat(fromFive.marginPercent()).isEqualByComparingTo("20.00");
        assertThat(fromFive.zone()).isEqualTo(Zone.DISCRETION);

        Line lineB = first.lines().get(1);
        assertThat(lineB.printProductTypeId()).as("the type banded with").isEqualTo(kraft);
        assertThat(lineB.zone()).isEqualTo(Zone.AT_OR_ABOVE_SUGGESTED);
        figures(lineB.figures(), 1, 1, 24_000, 12_000, 12_000, "50.00");

        Row second = page.items().get(1);
        figures(second.totals(), 1, 1, 33_000, 30_000, 3_000, "9.09");
        Tier belowFloor = second.lines().getFirst().tiers().getFirst();
        assertThat(belowFloor.zone()).isEqualTo(Zone.BELOW_FLOOR);
        assertThat(belowFloor.approval().approvedBy()).isEqualTo(world.manager.userId());
        assertThat(belowFloor.approval().reason()).isEqualTo("Khach quen");
        assertThat(belowFloor.approval().approvedAt()).isNotNull();
        assertThat(second.belowCost()).isFalse();

        Row third = page.items().get(0);
        figures(third.totals(), 1, 1, 21_600, 24_000, -2_400, "-11.11");
        assertThat(third.belowCost()).isTrue();
        Tier belowCost = third.lines().getFirst().tiers().getFirst();
        assertThat(belowCost.zone()).isEqualTo(Zone.BELOW_COST);
        money(belowCost.marginAmount(), -50);
        assertThat(belowCost.marginPercent()).isEqualByComparingTo("-11.11");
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

        // 84 000 + 33 000 + 21 600 = 138 600; 60 000 + 30 000 + 24 000 = 114 000; 24 600 / 138 600 = 17.749 %.
        figures(summary.total(), 3, 4, 138_600, 114_000, 24_600, "17.75");
        Figures summed = margins.page(quotesOf(c1), 0, 20).items().stream().map(Row::totals)
                .reduce(Figures.NONE, Figures::plus);
        assertThat(summed).isEqualTo(summary.total());
        figures(summary.byZone().get(Zone.DISCRETION), 1, 1, 60_000, 48_000, 12_000, "20.00");
        figures(summary.byZone().get(Zone.AT_OR_ABOVE_SUGGESTED), 1, 1, 24_000, 12_000, 12_000, "50.00");
        figures(summary.byZone().get(Zone.BELOW_FLOOR), 1, 1, 33_000, 30_000, 3_000, "9.09");
        figures(summary.byZone().get(Zone.BELOW_COST), 1, 1, 21_600, 24_000, -2_400, "-11.11");
        // The breaks shown: Q1 A from 1 and B (AT_OR_ABOVE), Q1 A from 5 (DISCRETION), Q2, Q3.
        assertThat(summary.tiersByZone().get(Zone.AT_OR_ABOVE_SUGGESTED).lines()).isEqualTo(2);
        assertThat(summary.tiersByZone().get(Zone.AT_OR_ABOVE_SUGGESTED).rows()).isEqualTo(1);
        assertThat(summary.tiersByZone().get(Zone.DISCRETION).lines()).isEqualTo(1);
        assertThat(summary.tiersByZone().get(Zone.BELOW_FLOOR).lines()).isEqualTo(1);
        assertThat(summary.tiersByZone().get(Zone.BELOW_COST).lines()).isEqualTo(1);
        assertThat(summary.bySalesUser()).containsOnlyKeys(c1.sales().userId());
        assertThat(summary.bySalesUser().get(c1.sales().userId())).isEqualTo(summary.total());
        // B on Q1 and Q3: 24 000 + 21 600 = 45 600, 12 000 + 24 000 = 36 000.
        figures(summary.byProductType().get(kraft), 2, 2, 45_600, 36_000, 9_600, "21.05");
        Figures others = summary.byProductType().entrySet().stream().filter(e -> !kraft.equals(e.getKey()))
                .map(java.util.Map.Entry::getValue).reduce(Figures.NONE, Figures::plus);
        assertThat(others.revenue()).isEqualByComparingTo("93000");
        assertThat(summary.plateCostBorneByCompany()).isNull();
    }

    @Test
    @DisplayName("Orders: the order the quote became, at the accepted prices; its plates borne by the company (none)")
    void ordersFigures() {
        QuoteMargins.Filter orders = new QuoteMargins.Filter(Basis.ORDERS, today, today, c1.sales().userId(), null,
                null, null, false);

        PageResponse<Row> page = margins.page(orders, 0, 20);

        assertThat(page.items()).singleElement().satisfies(row -> {
            assertThat(row.rowId()).isEqualTo(o1);
            assertThat(row.orderId()).isEqualTo(o1);
            assertThat(row.quoteId()).isEqualTo(q1.id());
            assertThat(row.orderNumber()).isNotBlank();
            assertThat(row.convertedAt()).isNotNull();
            figures(row.totals(), 1, 2, 84_000, 60_000, 24_000, "28.57");
            assertThat(row.lines()).allSatisfy(l -> assertThat(l.tiers()).as("the break sold only").hasSize(1));
            assertThat(row.lines().getFirst().tiers().getFirst().minCartons()).isEqualTo(5);
            money(row.plateCostBorneByCompany(), 0);
        });
        QuoteMargins.Summary summary = margins.summary(orders);
        figures(summary.total(), 1, 2, 84_000, 60_000, 24_000, "28.57");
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
        figures(typedSummary.total(), 1, 1, 21_600, 24_000, -2_400, "-11.11");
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
        figures(summaryBefore.total(), 3, 4, 138_600, 114_000, 24_600, "17.75");
    }

    @Test
    @DisplayName("A supplement: its CHANGE line replaces the order's line of the SKU, a SKU it removes is gone")
    void aSupplementReplacesTheLinesItPrices() {
        UUID orderLineA = jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ? AND sku = ?",
                UUID.class, o1, a.sku());
        UUID orderLineB = jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ? AND sku = ?",
                UUID.class, o1, b.sku());
        Quotes.QuoteView opened = supplements.open(c1.sales(), q1.id(), UUID.randomUUID(), null);
        Quotes.QuoteView edited = quotes.edit(c1.sales(), opened.id(), opened.version(), new Quotes.Draft(
                opened.validUntil(), opened.terms(), List.of(new Quotes.Line(a.sku(), 8,
                List.of(new Quotes.Tier(1, new BigDecimal("1500"))), false, null, BigDecimal.ZERO, null, orderLineA)),
                null, List.of(), null, null, null, null, DemoData.WAREHOUSE_HCM, List.of(orderLineB)));
        world.acceptedAsSent(c1, edited);
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.quote WHERE id = ?", String.class, edited.id()))
                .isEqualTo("CONVERTED");

        Row row = margins.page(new QuoteMargins.Filter(Basis.ORDERS, today, today, c1.sales().userId(), null, null,
                null, false), 0, 20).items().getFirst();

        assertThat(row.quoteNumber()).isEqualTo(q1.quoteNumber());
        assertThat(row.lines()).singleElement().satisfies(line -> {
            assertThat(line.quoteNumber()).isEqualTo(edited.quoteNumber());
            assertThat(line.role()).isEqualTo("CHANGE");
            assertThat(line.cartons()).isEqualTo(8);
            money(line.unitPrice(), 1500);
            money(line.unitCost(), 1000);
        });
        // 1 500 x 80 = 120 000; 1 000 x 80 = 80 000; 40 000 / 120 000 = 33.33 %.
        figures(row.totals(), 1, 1, 120_000, 80_000, 40_000, "33.33");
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
            int marginColumn = 15;
            assertThat(lines.getRow(header).getCell(marginColumn).getStringCellValue()).isNotBlank();
            assertThat(lines.getRow(header + 5).getCell(marginColumn).getNumericCellValue()).isEqualTo(24_600d);
            Sheet tiers = book.getSheetAt(1);
            assertThat(tiers.getLastRowNum()).as("5 breaks shown").isEqualTo(header + 5);
        }
    }
}
