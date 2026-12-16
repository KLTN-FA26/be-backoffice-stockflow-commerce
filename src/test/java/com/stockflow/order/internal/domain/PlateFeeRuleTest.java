package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B2.5: the plate fee is charged once per making of a plate set (KE-HOACH 3.11.5, every row of its table, and the
 * cases of 3.11.6). One row per case: the SKU's sets, and what the quote must do with its plate-fee line.
 */
class PlateFeeRuleTest {

    private static final String SKU = "LY12-ACME-01";
    private static final UUID ORDER = UUID.fromString("00000000-0000-7000-8000-0000000000a1");
    private static final Instant AT = Instant.parse("2026-12-01T03:00:00Z");

    /** A set of the SKU; {@code feeOrder} the order carrying its fee, or null; {@code base} the set it prints on. */
    private static PlateSet set(PlateSetCause cause, PlateSetStatus status, boolean perRun, boolean companyBorne,
                                UUID feeOrder, PlateRetiredKind retired, Long cost, UUID base) {
        UUID id = UUID.randomUUID();
        return new PlateSet(id, perRun ? "SCREEN" : "FLEXO", perRun, 4, cost == null ? null : BigDecimal.valueOf(cost),
                cause, companyBorne, feeOrder, cause.remake() ? null : UUID.randomUUID(), cause.remake() ? UUID.randomUUID() : null,
                cause == PlateSetCause.PARTIAL && base == null ? UUID.randomUUID() : base, status,
                status == PlateSetStatus.NOT_MADE || perRun ? null : UUID.randomUUID(),
                status == PlateSetStatus.NOT_MADE || perRun ? null : LocalDate.of(2026, 1, 5), null, null, retired,
                retired != null && retired.byPerson() ? "why" : null, null,
                status == PlateSetStatus.RETIRED ? AT : null, null, UUID.randomUUID(), AT, 0);
    }

    private static PlateSet set(PlateSetCause cause, PlateSetStatus status, boolean perRun, boolean companyBorne,
                                UUID feeOrder, PlateRetiredKind retired, long cost) {
        return set(cause, status, perRun, companyBorne, feeOrder, retired, cost, null);
    }

    private static PlateFeeRule.SetFacts facts(PlateSet set) {
        return new PlateFeeRule.SetFacts(set, false, null, false, false, false, null);
    }

    private static PlateFeeRule.SetFacts notMade(PlateSetCause cause, long cost) {
        return facts(set(cause, PlateSetStatus.NOT_MADE, false, cause.alwaysCompanyBorne(), null, null, cost));
    }

    private static PlateFeeRule.SetFacts inUse() {
        return facts(set(PlateSetCause.NEW_DESIGN, PlateSetStatus.IN_USE, false, false, null, null, 1_500_000));
    }

    private static PlateFeeRule.SetFacts expired() {
        return new PlateFeeRule.SetFacts(set(PlateSetCause.NEW_DESIGN, PlateSetStatus.IN_USE, false, false, null, null,
                1_500_000), true, LocalDate.of(2026, 7, 5), false, false, false, null);
    }

    private static PlateFeeRule.SetFacts retired(PlateRetiredKind kind, boolean remade) {
        return new PlateFeeRule.SetFacts(set(PlateSetCause.NEW_DESIGN, PlateSetStatus.RETIRED, false, false, null, kind,
                1_500_000), false, null, remade, false, false, null);
    }

    private static PlateFeeRule.SetFacts perRun() {
        return facts(set(PlateSetCause.PER_RUN, PlateSetStatus.IN_USE, true, false, null, null, 400_000));
    }

    /** A set built on {@code base} (a PARTIAL set, or a remake of one keeping it). */
    private static PlateFeeRule.SetFacts on(PlateFeeRule.SetFacts base, PlateSetCause cause, PlateSetStatus status,
                                            long cost) {
        return new PlateFeeRule.SetFacts(set(cause, status, false, cause.alwaysCompanyBorne(), null, null, cost,
                base.set().id()), false, null, false, false, false, base);
    }

    /** A set made while no order carried its fee (given back by an order cancelled before production). */
    private static PlateFeeRule.SetFacts madeUnpaid(long cost) {
        return new PlateFeeRule.SetFacts(set(PlateSetCause.NEW_DESIGN, PlateSetStatus.IN_USE, false, false, null, null,
                cost), false, null, false, false, true, null);
    }

    static Stream<Arguments> cases() {
        PlateFeeRule.SetFacts usableBase = inUse();
        PlateFeeRule.SetFacts unmadeBase = notMade(PlateSetCause.REMAKE_WORN, 1_000_000);
        PlateFeeRule.SetFacts carriedBase = facts(set(PlateSetCause.REMAKE_EXPIRED, PlateSetStatus.NOT_MADE, false,
                false, ORDER, null, 1_000_000));
        PlateFeeRule.SetFacts unpaidBase = madeUnpaid(1_000_000);
        return Stream.of(
                // KE-HOACH 3.11.5, row 1 / 3.11.6 "SKU mới, khuôn mới": the first making, nobody paid for it yet.
                Arguments.of("first making: a new design's set not made, no order carries it",
                        List.of(notMade(PlateSetCause.NEW_DESIGN, 1_200_000)), PlateFeeRule.Reason.FIRST_MAKING,
                        1_200_000L),
                // Row 2: PER_RUN - every order pays, nothing is recorded.
                Arguments.of("per run: a method that makes plates for every run", List.of(perRun()),
                        PlateFeeRule.Reason.PER_RUN, 400_000L),
                Arguments.of("per run, its cost never entered (backfilled): not ready (8-#3)",
                        List.of(facts(set(PlateSetCause.BACKFILL, PlateSetStatus.IN_USE, true, false, null, null,
                                null, null))), PlateFeeRule.Reason.PLATE_COST_MISSING, null),
                // Row 3: the customer's remake, after the storage time or the wear.
                Arguments.of("expired by storage, remade at the customer's cost",
                        List.of(retired(PlateRetiredKind.REPLACED, true), notMade(PlateSetCause.REMAKE_EXPIRED,
                                900_000)), PlateFeeRule.Reason.REMAKE, 900_000L),
                Arguments.of("worn out, remade at the customer's cost",
                        List.of(retired(PlateRetiredKind.WORN, true), notMade(PlateSetCause.REMAKE_WORN, 950_000)),
                        PlateFeeRule.Reason.REMAKE, 950_000L),
                Arguments.of("retired for another reason, remade at the customer's cost",
                        List.of(retired(PlateRetiredKind.OTHER, true), notMade(PlateSetCause.REMAKE_WORN, 950_000)),
                        PlateFeeRule.Reason.REMAKE, 950_000L),
                // Row 4: an order carries this making already (two drafts: the second one's line is refused).
                Arguments.of("fee already carried by an order not cancelled",
                        List.of(facts(set(PlateSetCause.NEW_DESIGN, PlateSetStatus.NOT_MADE, false, false, ORDER, null,
                                1_200_000))), PlateFeeRule.Reason.FEE_CARRIED, null),
                // Row 5: the company bears it.
                Arguments.of("company: the workshop damaged the set, not remade yet",
                        List.of(retired(PlateRetiredKind.DAMAGED_OR_LOST_BY_WORKSHOP, false)),
                        PlateFeeRule.Reason.COMPANY_BORNE, null),
                Arguments.of("company: the workshop's remake, not made yet",
                        List.of(retired(PlateRetiredKind.DAMAGED_OR_LOST_BY_WORKSHOP, true),
                                notMade(PlateSetCause.REMAKE_WORKSHOP, 1_100_000)),
                        PlateFeeRule.Reason.COMPANY_BORNE, null),
                Arguments.of("company: new plates at another producer than the keeper",
                        List.of(inUse(), notMade(PlateSetCause.REMAKE_PRODUCER, 1_300_000)),
                        PlateFeeRule.Reason.COMPANY_BORNE, null),
                Arguments.of("company: expired after the quote was agreed",
                        List.of(retired(PlateRetiredKind.REPLACED, true), facts(set(PlateSetCause.REMAKE_EXPIRED,
                                PlateSetStatus.NOT_MADE, false, true, null, null, 900_000))),
                        PlateFeeRule.Reason.COMPANY_BORNE, null),
                // Row 6: a usable set in use.
                Arguments.of("usable kept set at its keeper", List.of(inUse()), PlateFeeRule.Reason.USABLE_SET, null),
                Arguments.of("REUSE: a revision reusing its parent's plates, in use", List.of(inUse()),
                        PlateFeeRule.Reason.USABLE_SET, null),
                Arguments.of("REUSE: its parent's order already pays for the plates",
                        List.of(facts(set(PlateSetCause.NEW_DESIGN, PlateSetStatus.NOT_MADE, false, false, ORDER, null,
                                1_200_000))), PlateFeeRule.Reason.FEE_CARRIED, null),
                // Row 7: made again, at a cost nobody entered yet.
                Arguments.of("expired and not remade yet", List.of(expired()),
                        PlateFeeRule.Reason.PLATE_REMAKE_COST_MISSING, null),
                Arguments.of("worn out and not remade yet", List.of(retired(PlateRetiredKind.WORN, false)),
                        PlateFeeRule.Reason.PLATE_REMAKE_COST_MISSING, null),
                Arguments.of("retired for another reason and not remade yet",
                        List.of(retired(PlateRetiredKind.OTHER, false)), PlateFeeRule.Reason.PLATE_REMAKE_COST_MISSING,
                        null),
                // "Đơn mang phí": cancelled before the making - charged again; after production started - not.
                Arguments.of("order cancelled before production (release on its way): charged again",
                        List.of(new PlateFeeRule.SetFacts(set(PlateSetCause.NEW_DESIGN, PlateSetStatus.NOT_MADE, false,
                                false, ORDER, null, 1_200_000), false, null, false, true, false, null)),
                        PlateFeeRule.Reason.FIRST_MAKING, 1_200_000L),
                Arguments.of("order cancelled after production started: the plates exist, its order keeps the fee",
                        List.of(new PlateFeeRule.SetFacts(set(PlateSetCause.NEW_DESIGN, PlateSetStatus.IN_USE, false,
                                false, ORDER, null, 1_200_000), false, null, false, true, false, null)),
                        PlateFeeRule.Reason.USABLE_SET, null),
                // SOAT-CODE-8 BLOCKER: made while its fee was given back - the next quote pays it.
                Arguments.of("company-borne until carried: made while no order carries its fee (8-BLOCKER)",
                        List.of(madeUnpaid(1_200_000)), PlateFeeRule.Reason.UNPAID_MAKING, 1_200_000L),
                // 3.11.6 "Bản sửa thay một phần": the PARTIAL set's own making.
                Arguments.of("PARTIAL own making, on a usable base",
                        List.of(on(usableBase, PlateSetCause.PARTIAL, PlateSetStatus.NOT_MADE, 300_000)),
                        PlateFeeRule.Reason.FIRST_MAKING, 300_000L),
                Arguments.of("PARTIAL in use on a usable base",
                        List.of(on(usableBase, PlateSetCause.PARTIAL, PlateSetStatus.IN_USE, 300_000)),
                        PlateFeeRule.Reason.USABLE_SET, null),
                Arguments.of("PARTIAL in use on an expired base: the base is to be made again",
                        List.of(on(expired(), PlateSetCause.PARTIAL, PlateSetStatus.IN_USE, 300_000)),
                        PlateFeeRule.Reason.PLATE_REMAKE_COST_MISSING, null),
                // SOAT-CODE-9 #1: a base made again that nobody pays for is charged with the revision.
                Arguments.of("PARTIAL + unpaid base remake: both makings (9-#1)",
                        List.of(on(unmadeBase, PlateSetCause.PARTIAL, PlateSetStatus.NOT_MADE, 300_000)),
                        PlateFeeRule.Reason.FIRST_MAKING, 1_300_000L),
                Arguments.of("PARTIAL in use + unpaid base remake: the base's making only",
                        List.of(on(unmadeBase, PlateSetCause.PARTIAL, PlateSetStatus.IN_USE, 300_000)),
                        PlateFeeRule.Reason.REMAKE, 1_000_000L),
                Arguments.of("PARTIAL + base remake another order carries: the PARTIAL's own making only",
                        List.of(on(carriedBase, PlateSetCause.PARTIAL, PlateSetStatus.NOT_MADE, 300_000)),
                        PlateFeeRule.Reason.FIRST_MAKING, 300_000L),
                Arguments.of("PARTIAL + base made with its fee given back: both makings",
                        List.of(on(unpaidBase, PlateSetCause.PARTIAL, PlateSetStatus.NOT_MADE, 300_000)),
                        PlateFeeRule.Reason.FIRST_MAKING, 1_300_000L),
                Arguments.of("PARTIAL whose base's cost was never entered: not ready",
                        List.of(on(facts(set(PlateSetCause.BACKFILL, PlateSetStatus.NOT_MADE, false, false, null, null,
                                null, null)), PlateSetCause.PARTIAL, PlateSetStatus.NOT_MADE, 300_000)),
                        PlateFeeRule.Reason.PLATE_COST_MISSING, null),
                // "Làm đủ bộ": the full set replacing a PARTIAL set, by retirement reason.
                Arguments.of("full set, the PARTIAL's base worn (customer)",
                        List.of(retired(PlateRetiredKind.REPLACED, true), notMade(PlateSetCause.REMAKE_WORN,
                                1_400_000)), PlateFeeRule.Reason.REMAKE, 1_400_000L),
                Arguments.of("full set, the PARTIAL's base expired (customer, 9-#5)",
                        List.of(retired(PlateRetiredKind.REPLACED, true), notMade(PlateSetCause.REMAKE_WORN,
                                1_400_000)), PlateFeeRule.Reason.REMAKE, 1_400_000L),
                Arguments.of("full set, the PARTIAL's base retired OTHER (customer)",
                        List.of(retired(PlateRetiredKind.REPLACED, true), notMade(PlateSetCause.REMAKE_WORN,
                                1_400_000)), PlateFeeRule.Reason.REMAKE, 1_400_000L),
                Arguments.of("full set, the PARTIAL's base lost by the workshop (company)",
                        List.of(retired(PlateRetiredKind.REPLACED, true), notMade(PlateSetCause.REMAKE_WORKSHOP,
                                1_400_000)), PlateFeeRule.Reason.COMPANY_BORNE, null),
                Arguments.of("full set that took over the PARTIAL's fee order (9-MAJOR): carried",
                        List.of(retired(PlateRetiredKind.REPLACED, true), facts(set(PlateSetCause.REMAKE_WORN,
                                PlateSetStatus.NOT_MADE, false, false, ORDER, null, 1_400_000))),
                        PlateFeeRule.Reason.FEE_CARRIED, null),
                // Sets written by the backfill (SOAT-CODE-8 #3: no placeholder cost).
                Arguments.of("backfilled set not made, its fee on an earlier order",
                        List.of(facts(set(PlateSetCause.BACKFILL, PlateSetStatus.NOT_MADE, false, false, ORDER, null,
                                null, null))), PlateFeeRule.Reason.FEE_CARRIED, null),
                Arguments.of("cost not entered: a backfilled set not made, no fee yet (8-#3)",
                        List.of(facts(set(PlateSetCause.BACKFILL, PlateSetStatus.NOT_MADE, false, false, null, null,
                                null, null))), PlateFeeRule.Reason.PLATE_COST_MISSING, null),
                Arguments.of("a backfilled set not made, its cost entered since",
                        List.of(facts(set(PlateSetCause.BACKFILL, PlateSetStatus.NOT_MADE, false, false, null, null,
                                800_000L, null))), PlateFeeRule.Reason.FIRST_MAKING, 800_000L),
                // A SKU with no set: the approval always writes one; the quote waits for the coordinator.
                Arguments.of("no plate set at all", List.of(), PlateFeeRule.Reason.PLATE_SET_MISSING, null));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void decides(String name, List<PlateFeeRule.SetFacts> sets, PlateFeeRule.Reason reason, Long floor) {
        PlateFeeRule.Verdict verdict = PlateFeeRule.decide(SKU, sets);
        assertThat(verdict.reason()).isEqualTo(reason);
        assertThat(verdict.decision()).isEqualTo(reason.decision());
        if (floor == null) {
            assertThat(verdict.floor()).as("only a required fee has a floor").isNull();
            assertThat(verdict.prefill()).isNull();
            assertThat(verdict.setId()).isNull();
            assertThat(verdict.makings()).isEmpty();
            assertThat(verdict.recordedSets()).isEmpty();
        } else {
            assertThat(verdict.floor()).as("the floor is the makings' cost").isEqualByComparingTo(BigDecimal.valueOf(floor));
            assertThat(verdict.prefill()).as("prefilled with the floor").isEqualByComparingTo(verdict.floor());
            assertThat(verdict.setId()).isEqualTo(verdict.makings().getFirst().setId());
            assertThat(verdict.recordedSets()).as("a PER_RUN making is recorded on no order")
                    .hasSize(reason == PlateFeeRule.Reason.PER_RUN ? 0 : verdict.makings().size());
        }
    }

    @Test
    @DisplayName("A set shared by two SKUs of one quote is charged once, on the first SKU in code order")
    void aSharedSetIsChargedOnceOnAQuote() {
        PlateFeeRule.SetFacts shared = notMade(PlateSetCause.NEW_DESIGN, 1_200_000);
        Map<String, List<PlateFeeRule.SetFacts>> sets = new LinkedHashMap<>();
        sets.put("LY12-B", List.of(shared));
        sets.put("LY12-A", List.of(shared));
        Map<String, PlateFeeRule.Verdict> verdicts = PlateFeeRule.decide(List.of("LY12-B", "LY12-A"), sets);
        assertThat(verdicts.keySet()).as("in the order of the quote's lines").containsExactly("LY12-B", "LY12-A");
        assertThat(verdicts.get("LY12-A").reason()).isEqualTo(PlateFeeRule.Reason.FIRST_MAKING);
        assertThat(verdicts.get("LY12-B").reason()).isEqualTo(PlateFeeRule.Reason.SHARED_ON_QUOTE);
        assertThat(verdicts.get("LY12-B").refused()).isTrue();
    }

    @Test
    @DisplayName("A PER_RUN set shared by two SKUs charges both: each run is a making")
    void aSharedPerRunSetChargesEachSku() {
        PlateFeeRule.SetFacts shared = perRun();
        Map<String, PlateFeeRule.Verdict> verdicts = PlateFeeRule.decide(List.of("LY12-A", "LY12-B"),
                Map.of("LY12-A", List.of(shared), "LY12-B", List.of(shared)));
        assertThat(verdicts.values()).allSatisfy(v -> assertThat(v.reason()).isEqualTo(PlateFeeRule.Reason.PER_RUN));
    }

    @Test
    @DisplayName("A set not made wins over a set in use: an order prints with what it makes")
    void aSetNotMadeWinsOverOneInUse() {
        assertThat(PlateFeeRule.decide(SKU, List.of(inUse(), notMade(PlateSetCause.NEW_DESIGN, 1_000_000))).reason())
                .isEqualTo(PlateFeeRule.Reason.FIRST_MAKING);
        assertThat(PlateFeeRule.decide(SKU, List.of(notMade(PlateSetCause.NEW_DESIGN, 1_000_000), perRun())).reason())
                .as("a PER_RUN method makes every run").isEqualTo(PlateFeeRule.Reason.PER_RUN);
    }

    @Test
    @DisplayName("A set records its fee order once; a second order is refused, the same order is no change")
    void aSetCarriesOneFeeOrder() {
        PlateSet set = set(PlateSetCause.NEW_DESIGN, PlateSetStatus.NOT_MADE, false, false, null, null, 1_200_000);
        PlateSet carried = set.feeRecorded(ORDER);
        assertThat(carried.feeOrderId()).isEqualTo(ORDER);
        assertThat(carried.feeRecorded(ORDER)).isSameAs(carried);
        assertThatThrownBy(() -> carried.feeRecorded(UUID.randomUUID())).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.QUOTE_PLATE_FEE_REORDER);
        assertThat(carried.feeReleased().feeOrderId()).isNull();
        assertThatThrownBy(() -> perRun().set().feeRecorded(ORDER)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> notMade(PlateSetCause.REMAKE_WORKSHOP, 1).set().feeRecorded(ORDER))
                .isInstanceOf(IllegalStateException.class);
        PlateSet made = carried.made(UUID.randomUUID(), LocalDate.of(2026, 12, 2));
        assertThatThrownBy(made::feeReleased).as("made: the plates exist, the fee stays")
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("SOAT-CODE-9 #1: two revisions on one unpaid base remake - the base charged once, on the fee line the "
            + "quote already carries")
    void anUnpaidBaseIsChargedOnceAndStaysOnTheLineCarried() {
        PlateFeeRule.SetFacts base = notMade(PlateSetCause.REMAKE_WORN, 1_000_000);
        PlateFeeRule.SetFacts a = on(base, PlateSetCause.PARTIAL, PlateSetStatus.IN_USE, 300_000);
        PlateFeeRule.SetFacts b = on(base, PlateSetCause.PARTIAL, PlateSetStatus.NOT_MADE, 200_000);
        Map<String, List<PlateFeeRule.SetFacts>> sets = Map.of("LY12-A", List.of(a), "LY12-B", List.of(b));
        Map<String, PlateFeeRule.Verdict> first = PlateFeeRule.decide(List.of("LY12-A", "LY12-B"), sets);
        assertThat(first.get("LY12-A").floor()).isEqualByComparingTo("1000000");
        assertThat(first.get("LY12-B").floor()).as("its own plates only").isEqualByComparingTo("200000");
        Map<String, PlateFeeRule.Verdict> merged = PlateFeeRule.decide(List.of("LY12-A", "LY12-B"), sets,
                java.util.Set.of("LY12-B"));
        assertThat(merged.get("LY12-B").floor()).as("the line carried keeps the base (8-#4)")
                .isEqualByComparingTo("1200000");
        assertThat(merged.get("LY12-A").reason()).isEqualTo(PlateFeeRule.Reason.SHARED_ON_QUOTE);
    }

    @Test
    @DisplayName("SOAT-CODE-8 #3: a cost never entered is no cost, never 0; only a backfilled set may lack one")
    void noCostIsNoZero() {
        assertThatThrownBy(() -> set(PlateSetCause.NEW_DESIGN, PlateSetStatus.NOT_MADE, false, false, null, null,
                null, null)).isInstanceOf(IllegalStateException.class);
        PlateSet backfilled = set(PlateSetCause.BACKFILL, PlateSetStatus.NOT_MADE, false, false, null, null, null,
                null);
        assertThat(backfilled.costEntered()).isFalse();
        assertThat(backfilled.costCorrected(new BigDecimal("700000")).cost())
                .isEqualByComparingTo("700000");
    }

    @Test
    @DisplayName("SOAT-CODE-9 #1: a plate charge is the sum of its makings, each set once")
    void aPlateChargeSumsItsMakings() {
        UUID own = UUID.randomUUID();
        UUID base = UUID.randomUUID();
        QuoteFee.PlateCharge charge = QuoteFee.PlateCharge.of(List.of(
                new QuoteFee.PlateCharge.Making(own, PlateSetCause.PARTIAL, new BigDecimal("300000")),
                new QuoteFee.PlateCharge.Making(base, PlateSetCause.REMAKE_WORN, new BigDecimal("1000000"))));
        assertThat(charge.setId()).isEqualTo(own);
        assertThat(charge.cost()).isEqualByComparingTo("1300000");
        assertThatThrownBy(() -> QuoteFee.PlateCharge.of(List.of(
                new QuoteFee.PlateCharge.Making(own, PlateSetCause.PARTIAL, BigDecimal.ONE),
                new QuoteFee.PlateCharge.Making(own, PlateSetCause.PARTIAL, BigDecimal.ONE))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("A plate charge's zone: at or above the cost, or below it")
    void aPlateChargeZone() {
        QuoteFee.PlateCharge charge = new QuoteFee.PlateCharge(UUID.randomUUID(), PlateSetCause.NEW_DESIGN,
                new BigDecimal("1200000"));
        assertThat(charge.zone(new BigDecimal("1200000"))).isEqualTo(PriceZone.AT_OR_ABOVE_SUGGESTED);
        assertThat(charge.zone(new BigDecimal("1199999"))).isEqualTo(PriceZone.BELOW_FLOOR);
        assertThat(charge.zone(BigDecimal.ZERO)).as("a waiver is below the floor").isEqualTo(PriceZone.BELOW_FLOOR);
    }
}
