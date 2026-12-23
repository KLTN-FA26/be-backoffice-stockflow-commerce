package com.stockflow.order.internal.service;

import com.stockflow.design.api.DesignPrint;
import com.stockflow.design.api.SkuDesign;
import com.stockflow.design.api.SkuDesigns;
import com.stockflow.order.internal.domain.PlateFeeRule;
import com.stockflow.order.internal.domain.PlateSet;
import com.stockflow.order.internal.domain.PlateSetCause;
import com.stockflow.order.internal.domain.QuoteFee;
import com.stockflow.order.internal.repository.PlateUsageQuery;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What Sales read of a SKU's plates: new, in part, made again, per run, used again, or waiting for a price. */
class PlateWorksTest {

    private static final Instant NOW = Instant.parse("2026-12-23T03:00:00Z");
    private static final BigDecimal PRICE = new BigDecimal("500000");
    private static final UUID BY = UUID.randomUUID();
    private static final LocalDate KEPT_UNTIL = LocalDate.of(2027, 6, 30);

    private final PlateFees plates = mock(PlateFees.class);
    private final SkuDesigns designs = mock(SkuDesigns.class);
    private final PrintMethods methods = mock(PrintMethods.class);
    private final PlateUsageQuery usage = mock(PlateUsageQuery.class);
    private final PlateWorks works = new PlateWorks(plates, designs, methods, usage);

    @BeforeEach
    void catalogue() {
        when(methods.all()).thenReturn(List.of(
                new PrintMethodSummary(UUID.randomUUID(), "FLEXO", "In flexo", "ACTIVE", null, 1),
                new PrintMethodSummary(UUID.randomUUID(), "SCREEN", "In lụa", "ACTIVE", null, 2)));
        when(designs.ofSkus(anyCollection())).thenAnswer(call -> {
            Map<String, SkuDesign> found = new java.util.HashMap<>();
            for (Object sku : (java.util.Collection<?>) call.getArgument(0)) {
                if (!"NO-DESIGN".equals(sku)) {
                    found.put((String) sku, new SkuDesign((String) sku, UUID.randomUUID(), "Design", null,
                            UUID.randomUUID(), UUID.randomUUID(), "Project",
                            new DesignPrint("FLEXO", "In flexo", "ONE_SIDE", 4, 4, null, List.of())));
                }
            }
            return found;
        });
    }

    private static PlateSet set(PlateSetCause cause, int count, BigDecimal unitPrice, UUID builtOn) {
        boolean perRun = cause == PlateSetCause.PER_RUN;
        return PlateSet.born(UUID.randomUUID(), perRun ? "SCREEN" : "FLEXO", perRun, count, unitPrice, cause, false,
                cause.remake() ? null : UUID.randomUUID(), builtOn, BY, NOW);
    }

    private static PlateFeeRule.SetFacts facts(PlateSet set, PlateFeeRule.SetFacts base) {
        return new PlateFeeRule.SetFacts(set, false, null, false, base);
    }

    private PlateWork of(PlateFeeRule.SetFacts... sets) {
        when(plates.feeFacts(anyCollection())).thenReturn(Map.of("SKU", List.of(sets)));
        when(plates.keptUntil(anyCollection())).thenReturn(Map.of("SKU", KEPT_UNTIL));
        return works.of(List.of("SKU")).get("SKU");
    }

    @Test
    @DisplayName("a new set: every plate, the price of one and the amount")
    void newPlates() {
        PlateSet set = set(PlateSetCause.NEW_DESIGN, 4, PRICE, null);
        PlateWork work = of(facts(set, null));
        assertThat(work.decision()).isEqualTo("REQUIRED");
        assertThat(work.reason()).isEqualTo("FIRST_MAKING");
        assertThat(work.methodCode()).isEqualTo("FLEXO");
        assertThat(work.methodName()).isEqualTo("In flexo");
        assertThat(work.totalPlates()).isEqualTo(4);
        assertThat(work.keepUntil()).isEqualTo(KEPT_UNTIL);
        assertThat(work.makings()).containsExactly(new PlateWork.Making(set.id(), "NEW_DESIGN", 4, PRICE,
                new BigDecimal("2000000")));
    }

    @Test
    @DisplayName("part of the plates made again: the plates made of all those it prints with; a base nobody paid for is "
            + "a second making")
    void partOfThePlates() {
        PlateSet paid = set(PlateSetCause.NEW_DESIGN, 4, PRICE, null).feeRecorded(UUID.randomUUID())
                .made(UUID.randomUUID(), LocalDate.of(2026, 11, 1));
        PlateSet partial = set(PlateSetCause.PARTIAL, 1, PRICE, paid.id());
        PlateWork work = of(facts(partial, facts(paid, null)));
        assertThat(work.totalPlates()).isEqualTo(4);
        assertThat(work.makings()).containsExactly(new PlateWork.Making(partial.id(), "PARTIAL", 1, PRICE, PRICE));

        PlateSet remade = set(PlateSetCause.REMAKE_WORN, 4, PRICE, UUID.randomUUID());
        PlateSet onRemade = set(PlateSetCause.PARTIAL, 1, PRICE, remade.id());
        assertThat(of(facts(onRemade, facts(remade, null))).makings()).extracting(PlateWork.Making::cause,
                PlateWork.Making::plateCount).containsExactly(org.assertj.core.groups.Tuple.tuple("PARTIAL", 1),
                org.assertj.core.groups.Tuple.tuple("REMAKE_WORN", 4));
    }

    @Test
    @DisplayName("plates used as they are: nothing made, no amount; made for every run: that run's")
    void usedAgainAndPerRun() {
        PlateWork reused = of(facts(set(PlateSetCause.NEW_DESIGN, 4, PRICE, null).feeRecorded(UUID.randomUUID())
                .made(UUID.randomUUID(), LocalDate.of(2026, 11, 1)), null));
        assertThat(reused.decision()).isEqualTo("REFUSED");
        assertThat(reused.makings()).isEmpty();
        assertThat(reused.totalPlates()).isEqualTo(4);

        PlateWork perRun = of(facts(set(PlateSetCause.PER_RUN, 2, new BigDecimal("250000"), null), null));
        assertThat(perRun.reason()).isEqualTo("PER_RUN");
        assertThat(perRun.methodName()).as("the plates' own method").isEqualTo("In lụa");
        assertThat(perRun.makings()).singleElement().satisfies(m -> {
            assertThat(m.plateCount()).isEqualTo(2);
            assertThat(m.amount()).isEqualByComparingTo("500000");
        });
    }

    @Test
    @DisplayName("no price in the list: the making is named with its plates, no amount; a SKU with no plate set names "
            + "nothing")
    void waitingForAPrice() {
        PlateSet unpriced = set(PlateSetCause.NEW_DESIGN, 4, null, null);
        PlateWork work = of(facts(unpriced, null));
        assertThat(work.decision()).isEqualTo("NOT_READY");
        assertThat(work.reason()).isEqualTo("PLATE_COST_MISSING");
        assertThat(work.makings()).containsExactly(new PlateWork.Making(unpriced.id(), "NEW_DESIGN", 4, null, null));

        when(plates.feeFacts(anyCollection())).thenReturn(Map.of());
        PlateWork none = works.of(List.of("NO-DESIGN")).get("NO-DESIGN");
        assertThat(none.reason()).isEqualTo("PLATE_SET_MISSING");
        assertThat(none.methodCode()).isNull();
        assertThat(none.methodName()).isNull();
        assertThat(none.totalPlates()).isNull();
        assertThat(none.makings()).isEmpty();
    }

    @Test
    @DisplayName("a cost corrected by hand has an amount and no price of one plate")
    void correctedByHand() {
        PlateSet corrected = set(PlateSetCause.NEW_DESIGN, 4, PRICE, null).costCorrected(new BigDecimal("1700000"));
        assertThat(of(facts(corrected, null)).makings()).singleElement().satisfies(m -> {
            assertThat(m.unitPrice()).isNull();
            assertThat(m.amount()).isEqualByComparingTo("1700000");
        });
    }

    @Test
    @DisplayName("what a quote was sent with: the cost charged, the plates of the set, and one plate's price only when "
            + "it divides exactly")
    void charged() {
        UUID fee = UUID.randomUUID();
        UUID exact = UUID.randomUUID();
        UUID uneven = UUID.randomUUID();
        when(usage.plateCounts(Set.of(exact, uneven))).thenReturn(Map.of(exact, 4, uneven, 3));
        QuoteFee.PlateCharge charge = new QuoteFee.PlateCharge(exact, PlateSetCause.PARTIAL, new BigDecimal("3000000"),
                List.of(new QuoteFee.PlateCharge.Making(exact, PlateSetCause.PARTIAL, new BigDecimal("2000000")),
                        new QuoteFee.PlateCharge.Making(uneven, PlateSetCause.REMAKE_WORN, new BigDecimal("1000000"))));

        List<PlateWork.Making> makings = works.charged(Map.of(fee, charge)).get(fee);
        assertThat(makings).extracting(PlateWork.Making::plateCount).containsExactly(4, 3);
        assertThat(makings.get(0).unitPrice()).isEqualByComparingTo("500000");
        assertThat(makings.get(1).unitPrice()).as("1,000,000 over 3 plates is not a price").isNull();
        assertThat(makings.get(1).amount()).isEqualByComparingTo("1000000");
        assertThat(works.charged(Map.of())).isEmpty();
    }

    @Test
    @DisplayName("ten SKUs cost the reads of one")
    void oneReadWhateverTheSkus() {
        List<String> skus = java.util.stream.IntStream.range(0, 10).mapToObj(i -> "SKU-" + i).toList();
        when(plates.feeFacts(anyCollection())).thenReturn(Map.of());
        assertThat(works.of(skus)).hasSize(10);
        verify(plates, times(1)).feeFacts(anyCollection());
        verify(plates, times(1)).keptUntil(anyCollection());
        verify(designs, times(1)).ofSkus(anyCollection());
        verify(methods, times(1)).all();
    }
}
