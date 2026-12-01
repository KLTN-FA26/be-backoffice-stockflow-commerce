package com.stockflow.reporting.internal.domain;

import com.stockflow.reporting.internal.domain.FreightPnl.Carriage;
import com.stockflow.reporting.internal.domain.FreightPnl.Charge;
import com.stockflow.reporting.internal.domain.FreightPnl.Line;
import com.stockflow.reporting.internal.domain.FreightPnl.Result;
import com.stockflow.reporting.internal.domain.FreightPnl.Row;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The freight P&L's arithmetic (VC-15; HOP-DONG-API §1.12) and the worked example of §1.13 to the last VND.
 */
class FreightPnlTest {

    private static final UUID ORDER = UUID.randomUUID();
    private static final UUID LINE_A = UUID.randomUUID();
    private static final UUID LINE_B = UUID.randomUUID();
    private static final UUID LOAD_1 = UUID.randomUUID();
    private static final UUID LOAD_2 = UUID.randomUUID();

    private static BigDecimal d(String value) {
        return new BigDecimal(value);
    }

    /** §1.13: A 300 cartons at 7,333.3333 a carton, B 100 at 11,000; fee 3,200,200 excluding VAT. */
    private static Charge workedCharge(BigDecimal budgetB) {
        return new Charge(ORDER, d("3200200.0000"), d("0.0000"),
                List.of(new Line(LINE_A, d("7333.3333"), 300), new Line(LINE_B, budgetB, 100)));
    }

    /** Batch 1 (A150, B60) alone on its truck, booked at 1,900,000. */
    private static Carriage batchOne() {
        return new Carriage(LOAD_1, ORDER, d("1900000.0000"), BigDecimal.ONE, false, Map.of(LINE_A, 150, LINE_B, 60));
    }

    @Test
    @DisplayName("§1.13: cost 1,900,000 at share 1.0, fee allocated 1,706,773, margin -193,227 (-11.32 %)")
    void workedExample() {
        Result result = FreightPnl.of(List.of(batchOne()), Map.of(ORDER, workedCharge(d("11000.0000"))));

        Row row = result.rows().getFirst();
        assertThat(row.orderId()).isEqualTo(ORDER);
        assertThat(row.fee()).isEqualByComparingTo("3200200");
        assertThat(row.feeAllocated()).isEqualByComparingTo("1706773");
        assertThat(row.cost()).isEqualByComparingTo("1900000");
        assertThat(row.margin()).isEqualByComparingTo("-193227");
        assertThat(row.marginPercent()).isEqualByComparingTo("-11.32");
        assertThat(row.loads()).isEqualTo(1);
        assertThat(row.cartons()).isEqualTo(210);
        assertThat(row.unpricedLoads()).isZero();
        assertThat(row.weightBasis()).isEqualTo(FreightPnl.WeightBasis.BUDGET);
        assertThat(row.shareBasis()).isEqualTo(FreightPnl.ShareBasis.VOLUME);
        assertThat(row.feeAllocated().scale()).as("whole VND").isZero();

        assertThat(result.totals().orders()).isEqualTo(1);
        assertThat(result.totals().loads()).isEqualTo(1);
        assertThat(result.totals().feeAllocated()).isEqualByComparingTo("1706773");
        assertThat(result.totals().cost()).isEqualByComparingTo("1900000");
        assertThat(result.totals().margin()).isEqualByComparingTo("-193227");
        assertThat(result.totals().marginPercent()).isEqualByComparingTo("-11.32");
    }

    @Test
    @DisplayName("Both batches dispatched: the whole fee is allocated, the two trucks' prices are the cost")
    void wholeOrder() {
        Carriage batchTwo = new Carriage(LOAD_2, ORDER, d("1500000"), BigDecimal.ONE, false,
                Map.of(LINE_A, 150, LINE_B, 40));
        Row row = FreightPnl.of(List.of(batchOne(), batchTwo), Map.of(ORDER, workedCharge(d("11000.0000"))))
                .rows().getFirst();

        assertThat(row.feeAllocated()).isEqualByComparingTo("3200200");
        assertThat(row.cost()).isEqualByComparingTo("3400000");
        assertThat(row.margin()).isEqualByComparingTo("-199800");
        assertThat(row.loads()).isEqualTo(2);
        assertThat(row.cartons()).isEqualTo(400);
    }

    @Test
    @DisplayName("fee = SHIPPING_FEE excluding VAT less what was waived, spread by the period's cartons")
    void waiverComesOffTheFee() {
        Charge charge = new Charge(ORDER, d("1000000"), d("200000"), List.of(new Line(LINE_A, d("1000"), 10)));
        Carriage carriage = new Carriage(LOAD_1, ORDER, d("300000"), BigDecimal.ONE, false, Map.of(LINE_A, 5));

        Row row = FreightPnl.of(List.of(carriage), Map.of(ORDER, charge)).rows().getFirst();

        assertThat(row.fee()).isEqualByComparingTo("800000");
        assertThat(row.feeAllocated()).as("800,000 x 5 / 10").isEqualByComparingTo("400000");
        assertThat(row.margin()).isEqualByComparingTo("100000");
        assertThat(row.marginPercent()).isEqualByComparingTo("25.00");
    }

    @Test
    @DisplayName("A line without a budget: every carton weighs 1 (weightBasis CARTONS)")
    void cartonsWhenALineLacksABudget() {
        Row row = FreightPnl.of(List.of(batchOne()), Map.of(ORDER, workedCharge(null))).rows().getFirst();

        assertThat(row.weightBasis()).isEqualTo(FreightPnl.WeightBasis.CARTONS);
        assertThat(row.feeAllocated()).as("3,200,200 x 210 / 400").isEqualByComparingTo("1680105");
        assertThat(row.cost()).isEqualByComparingTo("1900000");
    }

    @Test
    @DisplayName("A load shared by carton count (a carton without size): its share is the count's, shareBasis MIXED")
    void countFallback() {
        BigDecimal quarter = BigDecimal.ONE.divide(BigDecimal.valueOf(4), MathContext.DECIMAL128);
        Carriage byCount = new Carriage(LOAD_2, ORDER, d("1000000"), quarter, true, Map.of(LINE_A, 10));

        Row row = FreightPnl.of(List.of(batchOne(), byCount), Map.of(ORDER, workedCharge(d("11000.0000"))))
                .rows().getFirst();

        assertThat(row.cost()).as("1,900,000 + 1,000,000 / 4").isEqualByComparingTo("2150000");
        assertThat(row.shareBasis()).isEqualTo(FreightPnl.ShareBasis.MIXED);
    }

    @Test
    @DisplayName("Two orders on one truck pay for their own room; an unpriced load is counted and adds no cost")
    void sharedAndUnpricedLoads() {
        UUID other = UUID.randomUUID();
        UUID otherLine = UUID.randomUUID();
        BigDecimal tenElevenths = BigDecimal.TEN.divide(BigDecimal.valueOf(11), MathContext.DECIMAL128);
        BigDecimal oneEleventh = BigDecimal.ONE.divide(BigDecimal.valueOf(11), MathContext.DECIMAL128);
        List<Carriage> carriages = List.of(
                new Carriage(LOAD_1, ORDER, d("1100000"), tenElevenths, false, Map.of(LINE_A, 5)),
                new Carriage(LOAD_1, other, d("1100000"), oneEleventh, false, Map.of(otherLine, 1)),
                new Carriage(LOAD_2, other, null, BigDecimal.ONE, false, Map.of(otherLine, 1)));
        Map<UUID, Charge> charges = Map.of(
                ORDER, new Charge(ORDER, d("900000"), d("0"), List.of(new Line(LINE_A, d("1000"), 5),
                        new Line(LINE_B, d("2000"), 2))),
                other, new Charge(other, d("0"), d("0"), List.of(new Line(otherLine, null, 2))));

        Result result = FreightPnl.of(carriages, charges);

        Row first = result.rows().get(0);
        assertThat(first.orderId()).isEqualTo(ORDER);
        assertThat(first.feeAllocated()).as("900,000 x 5,000 / 9,000").isEqualByComparingTo("500000");
        assertThat(first.cost()).isEqualByComparingTo("1000000");
        assertThat(first.marginPercent()).isEqualByComparingTo("-100.00");
        Row second = result.rows().get(1);
        assertThat(second.cost()).isEqualByComparingTo("100000");
        assertThat(second.feeAllocated()).isEqualByComparingTo("0");
        assertThat(second.marginPercent()).as("nothing of a fee to compare with").isNull();
        assertThat(second.loads()).isEqualTo(2);
        assertThat(second.unpricedLoads()).isEqualTo(1);
        assertThat(second.weightBasis()).isEqualTo(FreightPnl.WeightBasis.CARTONS);

        assertThat(result.totals().orders()).isEqualTo(2);
        assertThat(result.totals().loads()).isEqualTo(2);
        assertThat(result.totals().unpricedLoads()).isEqualTo(1);
        assertThat(result.totals().cost()).isEqualByComparingTo("1100000");
        assertThat(result.totals().margin()).isEqualByComparingTo("-600000");
        assertThat(result.totals().marginPercent()).isEqualByComparingTo("-120.00");
    }

    @Test
    @DisplayName("Rows round once each; totals sum the unrounded figures and round once")
    void totalsRoundedOnce() {
        UUID other = UUID.randomUUID();
        // Each order: a fee of 1 over 5 cartons, 2 of them left: 0.4 allocated - 0 on its row, 1 in the total.
        Charge one = new Charge(ORDER, d("1"), d("0"), List.of(new Line(LINE_A, null, 5)));
        Charge two = new Charge(other, d("1"), d("0"), List.of(new Line(LINE_B, null, 5)));
        List<Carriage> carriages = List.of(
                new Carriage(LOAD_1, ORDER, d("0"), BigDecimal.ONE, false, Map.of(LINE_A, 2)),
                new Carriage(LOAD_2, other, d("0"), BigDecimal.ONE, false, Map.of(LINE_B, 2)));

        Result result = FreightPnl.of(carriages, Map.of(ORDER, one, other, two));

        assertThat(result.rows()).allSatisfy(row -> assertThat(row.feeAllocated()).isEqualByComparingTo("0"));
        assertThat(result.totals().feeAllocated()).as("0.4 + 0.4 rounded once").isEqualByComparingTo("1");
        assertThat(result.totals().margin()).isEqualByComparingTo("1");
    }

    @Test
    @DisplayName("An order the order module did not answer counts a fee of zero; no carriage, no row")
    void missingChargeAndEmpty() {
        Row row = FreightPnl.of(List.of(batchOne()), Map.of()).rows().getFirst();
        assertThat(row.fee()).isEqualByComparingTo("0");
        assertThat(row.feeAllocated()).isEqualByComparingTo("0");
        assertThat(row.cost()).isEqualByComparingTo("1900000");
        assertThat(row.weightBasis()).isEqualTo(FreightPnl.WeightBasis.CARTONS);

        Result empty = FreightPnl.of(List.of(), Map.of());
        assertThat(empty.rows()).isEmpty();
        assertThat(empty.totals().orders()).isZero();
        assertThat(empty.totals().feeAllocated()).isEqualByComparingTo("0");
        assertThat(empty.totals().marginPercent()).isNull();
    }

    // ------------------------------------------------------- redelivery: each carton earns its share once (2026-12-01)

    /** Batch 1 brought back and delivered again on its own truck, booked at 1,200,000. */
    private static Carriage batchOneAgain() {
        return new Carriage(LOAD_2, ORDER, d("1200000.0000"), BigDecimal.ONE, false, Map.of(LINE_A, 150, LINE_B, 60),
                Map.of(LINE_A, 150, LINE_B, 60));
    }

    @Test
    @DisplayName("review fix 2026-12-01: batch 1 delivered, brought back and redelivered in one period - its fee share "
            + "counted once (1,706,773), both trucks' prices the cost")
    void redeliveredInOnePeriod() {
        Row row = FreightPnl.of(List.of(batchOne(), batchOneAgain()), Map.of(ORDER, workedCharge(d("11000.0000"))))
                .rows().getFirst();

        assertThat(row.feeAllocated()).as("not 2 x 1,706,773").isEqualByComparingTo("1706773");
        assertThat(row.cost()).isEqualByComparingTo("3100000");
        assertThat(row.margin()).isEqualByComparingTo("-1393227");
        assertThat(row.loads()).isEqualTo(2);
        assertThat(row.cartons()).as("the cartons that travelled, both trips").isEqualTo(420);
    }

    @Test
    @DisplayName("review fix 2026-12-01: redelivered in the next period - that period earns nothing of the fee for it, "
            + "and its truck is a cost; the two periods together allocate the batch's share once")
    void redeliveredInTheNextPeriod() {
        Map<UUID, Charge> charge = Map.of(ORDER, workedCharge(d("11000.0000")));
        Row first = FreightPnl.of(List.of(batchOne()), charge).rows().getFirst();
        Row second = FreightPnl.of(List.of(batchOneAgain()), charge,
                Map.of(ORDER, Map.of(LINE_A, 150, LINE_B, 60))).rows().getFirst();

        assertThat(first.feeAllocated()).isEqualByComparingTo("1706773");
        assertThat(second.feeAllocated()).isEqualByComparingTo("0");
        assertThat(second.cost()).isEqualByComparingTo("1200000");
        assertThat(second.marginPercent()).isNull();
    }

    @Test
    @DisplayName("review fix 2026-12-01: a load booked after the change with no price (UNAVAILABLE) is unpriced, and "
            + "counted apart from loads booked before the price was recorded")
    void priceUnavailableIsToldFromHistory() {
        Carriage unavailable = new Carriage(LOAD_1, ORDER, null, BigDecimal.ONE, false, Map.of(LINE_A, 150),
                Map.of(), true);
        Carriage legacy = new Carriage(LOAD_2, ORDER, null, BigDecimal.ONE, false, Map.of(LINE_B, 60));
        Result result = FreightPnl.of(List.of(unavailable, legacy), Map.of(ORDER, workedCharge(d("11000.0000"))));

        assertThat(result.rows().getFirst().unpricedLoads()).isEqualTo(2);
        assertThat(result.rows().getFirst().priceUnavailableLoads()).isEqualTo(1);
        assertThat(result.rows().getFirst().cost()).isEqualByComparingTo("0");
        assertThat(result.totals().unpricedLoads()).isEqualTo(2);
        assertThat(result.totals().priceUnavailableLoads()).isEqualTo(1);
    }

    @Test
    @DisplayName("review fix 2026-12-01: a line's cartons count at most up to its net cartons over every period, so the "
            + "fee allocated never exceeds the fee - even for cartons not marked as a redelivery")
    void theAllocationIsCappedAtTheFee() {
        Map<UUID, Charge> charge = Map.of(ORDER, workedCharge(d("11000.0000")));
        // Everything already left before the period; a further 150 A cartons (a replacement, say) leave now.
        Carriage more = new Carriage(LOAD_2, ORDER, d("900000"), BigDecimal.ONE, false, Map.of(LINE_A, 150));
        Row capped = FreightPnl.of(List.of(more), charge, Map.of(ORDER, Map.of(LINE_A, 300, LINE_B, 100)))
                .rows().getFirst();
        assertThat(capped.feeAllocated()).isEqualByComparingTo("0");
        assertThat(capped.cost()).isEqualByComparingTo("900000");

        // Two loads of the whole order in one period, unmarked: still the fee, never twice it.
        Carriage whole = new Carriage(LOAD_1, ORDER, d("1"), BigDecimal.ONE, false, Map.of(LINE_A, 300, LINE_B, 100));
        Carriage again = new Carriage(LOAD_2, ORDER, d("1"), BigDecimal.ONE, false, Map.of(LINE_A, 300, LINE_B, 100));
        assertThat(FreightPnl.of(List.of(whole, again), charge).rows().getFirst().feeAllocated())
                .isEqualByComparingTo("3200200");
    }
}
