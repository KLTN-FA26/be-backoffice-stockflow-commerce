package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The plate set's lifecycle (KE-HOACH 3.11.3; LUONG-NGHIEP-VU 4.2): born NOT_MADE (or IN_USE when made for every run),
 * made at a warehouse, moved, extended, its cost corrected only before it is made, retired for good; EXPIRED worked out
 * from the day, the pieces printed and the method's limits.
 */
class PlateSetTest {

    private static final UUID BY = UUID.randomUUID();
    private static final UUID WAREHOUSE_A = UUID.randomUUID();
    private static final UUID WAREHOUSE_B = UUID.randomUUID();
    private static final Instant NOW = Instant.parse("2026-12-15T03:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 15);
    private static final PlateLimits FLEXO = new PlateLimits(false, 18, 500_000L);
    private static final PlateLimits SCREEN = new PlateLimits(true, null, null);

    private static PlateSet kept() {
        return PlateSet.born(UUID.randomUUID(), "FLEXO", false, 4, new BigDecimal("375000"), PlateSetCause.NEW_DESIGN,
                false, UUID.randomUUID(), null, BY, NOW);
    }

    private static PlateSet perRun() {
        return PlateSet.born(UUID.randomUUID(), "SCREEN", true, 2, new BigDecimal("200000"), PlateSetCause.PER_RUN,
                false, UUID.randomUUID(), null, BY, NOW);
    }

    private static ErrorCode refusal(Runnable move) {
        try {
            move.run();
        } catch (BusinessException ex) {
            return ex.errorCode();
        }
        throw new AssertionError("accepted");
    }

    @Test
    @DisplayName("a kept set is born NOT_MADE, kept by nobody; a set made for every run IN_USE")
    void birth() {
        assertThat(kept().status()).isEqualTo(PlateSetStatus.NOT_MADE);
        assertThat(kept().holderWorkshopId()).isNull();
        assertThat(perRun().status()).isEqualTo(PlateSetStatus.IN_USE);
        assertThat(perRun().holderWorkshopId()).isNull();
    }

    @Test
    @DisplayName("a remake at another warehouse or after the workshop's damage is always borne by the company")
    void companyBorneRemakes() {
        PlateSet base = kept();
        PlateSet remake = PlateSet.born(UUID.randomUUID(), "FLEXO", false, 4, new BigDecimal("225000"),
                PlateSetCause.REMAKE_PRODUCER, false, null, base.id(), BY, NOW);
        assertThat(remake.companyBorne()).isTrue();
        PlateSet expiredRemake = PlateSet.born(UUID.randomUUID(), "FLEXO", false, 4, new BigDecimal("225000"),
                PlateSetCause.REMAKE_EXPIRED, false, null, base.id(), BY, NOW);
        assertThat(expiredRemake.companyBorne()).isFalse();
    }

    @Test
    @DisplayName("a cost not whole or not above 0 is refused")
    void cost() {
        assertThat(refusal(() -> PlateSet.requireCost(BigDecimal.ZERO))).isEqualTo(ErrorCode.PLATE_SET_INVALID);
        assertThat(refusal(() -> PlateSet.requireCost(new BigDecimal("10.5")))).isEqualTo(ErrorCode.PLATE_SET_INVALID);
        assertThat(refusal(() -> PlateSet.requireCost(null))).isEqualTo(ErrorCode.PLATE_SET_INVALID);
        assertThat(PlateSet.requireCost(new BigDecimal("10.00"))).isEqualByComparingTo("10");
    }

    @Test
    @DisplayName("made once, at a warehouse that keeps it; moved only to another warehouse")
    void madeAndMoved() {
        PlateSet made = kept().made(WAREHOUSE_A, TODAY);
        assertThat(made.status()).isEqualTo(PlateSetStatus.IN_USE);
        assertThat(made.holderWorkshopId()).isEqualTo(WAREHOUSE_A);
        assertThat(refusal(() -> made.made(WAREHOUSE_B, TODAY))).isEqualTo(ErrorCode.PLATE_SET_STATE_INVALID);
        assertThat(refusal(() -> made.transferredTo(WAREHOUSE_A))).isEqualTo(ErrorCode.PLATE_SET_STATE_INVALID);
        assertThat(made.transferredTo(WAREHOUSE_B).holderWorkshopId()).isEqualTo(WAREHOUSE_B);
        assertThat(refusal(() -> kept().transferredTo(WAREHOUSE_B))).isEqualTo(ErrorCode.PLATE_SET_STATE_INVALID);
        assertThat(refusal(() -> perRun().transferredTo(WAREHOUSE_B))).isEqualTo(ErrorCode.PLATE_SET_STATE_INVALID);
    }

    @Test
    @DisplayName("the cost is corrected only before the plates are made, or for a set made for every run")
    void costCorrected() {
        assertThat(kept().costCorrected(new BigDecimal("1600000")).cost()).isEqualByComparingTo("1600000");
        assertThat(perRun().costCorrected(new BigDecimal("450000")).cost()).isEqualByComparingTo("450000");
        assertThat(kept().costCorrected(new BigDecimal("1600000")).unitPrice()).as("it leaves the price list").isNull();
        PlateSet made = kept().made(WAREHOUSE_A, TODAY);
        assertThat(refusal(() -> made.costCorrected(new BigDecimal("1600000"))))
                .isEqualTo(ErrorCode.PLATE_SET_STATE_INVALID);
        assertThat(refusal(() -> kept().costCorrected(new BigDecimal("1500000")))).isEqualTo(ErrorCode.PLATE_SET_INVALID);
    }

    @Test
    @DisplayName("born at the listed price: one plate's price times the plates; with no price, or no plate, no cost and "
            + "nothing refused")
    void bornAtTheListedPrice() {
        assertThat(kept().cost()).isEqualByComparingTo("1500000");
        assertThat(kept().unitPrice()).isEqualByComparingTo("375000");
        PlateSet unpriced = PlateSet.born(UUID.randomUUID(), "FLEXO", false, 4, null, PlateSetCause.NEW_DESIGN, false,
                UUID.randomUUID(), null, BY, NOW);
        assertThat(unpriced.cost()).isNull();
        assertThat(unpriced.unitPrice()).isNull();
        assertThat(unpriced.waitsForPrice()).isTrue();
        PlateSet noPlate = PlateSet.born(UUID.randomUUID(), "FLEXO", false, 0, new BigDecimal("375000"),
                PlateSetCause.NEW_DESIGN, false, UUID.randomUUID(), null, BY, NOW);
        assertThat(noPlate.cost()).as("never 0").isNull();
        assertThat(noPlate.unitPrice()).isNull();
        assertThat(noPlate.waitsForPrice()).as("no plate to price").isFalse();
    }

    @Test
    @DisplayName("a price saved later: a set waiting takes it whoever bears it and whether or not it is made; a set nobody "
            + "pays yet follows a change; one carried, borne, made, retired or corrected by hand does not")
    void aLaterPrice() {
        BigDecimal price = new BigDecimal("500000");
        PlateSet unpriced = PlateSet.born(UUID.randomUUID(), "FLEXO", false, 4, null, PlateSetCause.NEW_DESIGN, false,
                UUID.randomUUID(), null, BY, NOW);
        assertThat(unpriced.priced(price).cost()).isEqualByComparingTo("2000000");
        assertThat(unpriced.priced(price).unitPrice()).isEqualByComparingTo("500000");
        assertThat(unpriced.made(WAREHOUSE_A, TODAY).priced(price).cost()).as("made before its price was known")
                .isEqualByComparingTo("2000000");
        PlateSet borne = PlateSet.born(UUID.randomUUID(), "FLEXO", false, 4, null, PlateSetCause.REMAKE_WORKSHOP, true,
                null, UUID.randomUUID(), BY, NOW);
        assertThat(borne.waitsForPrice()).isTrue();
        assertThat(borne.made(WAREHOUSE_A, TODAY).priced(price).cost()).isEqualByComparingTo("2000000");
        assertThat(unpriced.retired(PlateRetiredKind.OTHER, "x", BY, NOW).waitsForPrice()).isFalse();

        assertThat(kept().priced(price).cost()).isEqualByComparingTo("2000000");
        assertThat(perRun().priced(price).cost()).as("the next runs").isEqualByComparingTo("1000000");
        for (PlateSet settled : List.of(kept().feeRecorded(UUID.randomUUID()), kept().made(WAREHOUSE_A, TODAY),
                kept().costCorrected(new BigDecimal("1600000")), perRun().costCorrected(new BigDecimal("450000")),
                kept().retired(PlateRetiredKind.OTHER, "x", BY, NOW),
                PlateSet.born(UUID.randomUUID(), "FLEXO", false, 4, price, PlateSetCause.REMAKE_WORKSHOP, true, null,
                        UUID.randomUUID(), BY, NOW))) {
            assertThat(settled.followsPriceList()).isFalse();
            assertThatThrownBy(() -> settled.priced(price)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    @DisplayName("a kept set expires 18 months after its last production, or past its life in pieces")
    void expiry() {
        PlateSet made = kept().made(WAREHOUSE_A, LocalDate.of(2025, 1, 10));
        PlateUsage lastUsed = new PlateUsage(LocalDate.of(2025, 6, 1), 100_000);
        assertThat(made.keepUntil(FLEXO, lastUsed)).isEqualTo(LocalDate.of(2026, 12, 1));
        assertThat(made.expired(FLEXO, lastUsed, TODAY)).isTrue();
        assertThat(made.expired(FLEXO, new PlateUsage(LocalDate.of(2025, 7, 1), 100_000), TODAY)).isFalse();
        assertThat(made.expired(FLEXO, new PlateUsage(LocalDate.of(2026, 11, 1), 500_000), TODAY)).isTrue();
        // Not made yet, or made for every run: never expired.
        assertThat(kept().expired(FLEXO, PlateUsage.NONE, TODAY)).isFalse();
        assertThat(perRun().expired(SCREEN, PlateUsage.NONE, TODAY)).isFalse();
        assertThat(made.usable(FLEXO, lastUsed, TODAY)).isFalse();
    }

    @Test
    @DisplayName("an extension keeps an expired set usable: by a later day, or by more pieces")
    void extension() {
        PlateSet made = kept().made(WAREHOUSE_A, LocalDate.of(2025, 1, 10));
        PlateUsage worn = new PlateUsage(LocalDate.of(2026, 11, 1), 500_000);
        PlateSet more = made.extended(null, 50_000L, TODAY);
        assertThat(more.expired(FLEXO, worn, TODAY)).isFalse();
        assertThat(more.extended(null, 10_000L, TODAY).extendedUnits()).isEqualTo(60_000L);

        PlateUsage idle = new PlateUsage(LocalDate.of(2025, 6, 1), 0);
        PlateSet later = made.extended(TODAY.plusMonths(3), null, TODAY);
        assertThat(later.keepUntil(FLEXO, idle)).isEqualTo(TODAY.plusMonths(3));
        assertThat(later.expired(FLEXO, idle, TODAY)).isFalse();

        assertThat(refusal(() -> made.extended(null, null, TODAY))).isEqualTo(ErrorCode.PLATE_SET_INVALID);
        assertThat(refusal(() -> made.extended(TODAY, null, TODAY))).isEqualTo(ErrorCode.PLATE_SET_INVALID);
        assertThat(refusal(() -> made.extended(null, 0L, TODAY))).isEqualTo(ErrorCode.PLATE_SET_INVALID);
        assertThat(refusal(() -> kept().extended(null, 10L, TODAY))).isEqualTo(ErrorCode.PLATE_SET_STATE_INVALID);
        assertThat(refusal(() -> perRun().extended(null, 10L, TODAY))).isEqualTo(ErrorCode.PLATE_SET_STATE_INVALID);
    }

    @Test
    @DisplayName("retired for good; the coordinator's own reasons need the reason")
    void retirement() {
        PlateSet made = kept().made(WAREHOUSE_A, TODAY);
        assertThat(refusal(() -> made.retired(PlateRetiredKind.WORN, " ", BY, NOW)))
                .isEqualTo(ErrorCode.PLATE_SET_INVALID);
        PlateSet retired = made.retired(PlateRetiredKind.WORN, "mòn", BY, NOW);
        assertThat(retired.status()).isEqualTo(PlateSetStatus.RETIRED);
        assertThat(retired.live()).isFalse();
        assertThat(refusal(() -> retired.retired(PlateRetiredKind.OTHER, "x", BY, NOW)))
                .isEqualTo(ErrorCode.PLATE_SET_STATE_INVALID);
        assertThat(kept().retired(PlateRetiredKind.SKU_RETIRED, null, null, NOW).retiredKind())
                .isEqualTo(PlateRetiredKind.SKU_RETIRED);
        assertThat(refusal(() -> made.retired(PlateRetiredKind.OTHER, "x".repeat(501), BY, NOW)))
                .isEqualTo(ErrorCode.PLATE_SET_INVALID);
    }

    @Test
    @DisplayName("SOAT-LUONG-A A2: the company bears expired plates made again only for a quote agreed before the "
            + "expiry, and with a reason")
    void expiryBorneByTheCompanyOnlyWithItsCase() {
        assertThat(refusal(() -> PlateSet.requireExpiryBorne(null, true))).isEqualTo(ErrorCode.PLATE_SET_INVALID);
        assertThat(refusal(() -> PlateSet.requireExpiryBorne("  ", true))).isEqualTo(ErrorCode.PLATE_SET_INVALID);
        assertThat(refusal(() -> PlateSet.requireExpiryBorne("quote sent 01/12", false)))
                .isEqualTo(ErrorCode.PLATE_SET_STATE_INVALID);
        PlateSet.requireExpiryBorne("quote sent 01/12, before the storage day", true);
    }

    @Test
    @DisplayName("a row that breaks a CHECK fails on load")
    void invariants() {
        assertThatThrownBy(() -> new PlateSet(UUID.randomUUID(), "SCREEN", true, 2, BigDecimal.ONE, null,
                PlateSetCause.PER_RUN, false, null, PlateFeeState.NONE, null, null, null, PlateSetStatus.IN_USE, WAREHOUSE_A, TODAY, null, null,
                null, null, null, null, null, BY, NOW, 0)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new PlateSet(UUID.randomUUID(), "FLEXO", false, 2, BigDecimal.ONE, null,
                PlateSetCause.PARTIAL, false, null, PlateFeeState.OWED, null, null, null, PlateSetStatus.NOT_MADE, null, null, null, null,
                null, null, null, null, null, BY, NOW, 0)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("a price of one plate that does not make the cost, or without one, fails on load")
    void theUnitPriceMakesTheCost() {
        for (BigDecimal[] costAndPrice : new BigDecimal[][] {{new BigDecimal("999"), new BigDecimal("500")},
                {null, new BigDecimal("500")}, {BigDecimal.ZERO, null}, {BigDecimal.TEN.negate(), new BigDecimal("-5")}}) {
            assertThatThrownBy(() -> new PlateSet(UUID.randomUUID(), "FLEXO", false, 2, costAndPrice[0], costAndPrice[1],
                    PlateSetCause.NEW_DESIGN, false, null, PlateFeeState.OWED, null, null, null, PlateSetStatus.NOT_MADE,
                    null, null, null, null, null, null, null, null, null, BY, NOW, 0))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    private static PlateSet partialOn(UUID base) {
        return PlateSet.born(UUID.randomUUID(), "FLEXO", false, 1, new BigDecimal("600000"), PlateSetCause.PARTIAL,
                false, UUID.randomUUID(), base, BY, NOW);
    }

    @Test
    @DisplayName("D3: a live PARTIAL set adopts the remake of its base - its own plates, status and keeper unchanged")
    void partialAdoptsItsBaseRemade() {
        PlateSet base = kept();
        PlateSet partial = partialOn(base.id()).made(WAREHOUSE_A, TODAY);
        for (PlateSetCause cause : java.util.List.of(PlateSetCause.REMAKE_EXPIRED, PlateSetCause.REMAKE_WORN,
                PlateSetCause.REMAKE_WORKSHOP)) {
            PlateSet remade = PlateSet.born(UUID.randomUUID(), "FLEXO", false, 4, new BigDecimal("225000"), cause,
                    cause == PlateSetCause.REMAKE_WORKSHOP, null, base.id(), BY, NOW);
            PlateSet adopted = partial.baseAdopted(remade);
            assertThat(adopted.baseSetId()).isEqualTo(remade.id());
            assertThat(adopted.basedOnSetId()).as("a PARTIAL set replaces no set (9-#2)").isNull();
            assertThat(adopted.status()).isEqualTo(PlateSetStatus.IN_USE);
            assertThat(adopted.holderWorkshopId()).isEqualTo(WAREHOUSE_A);
            assertThat(adopted.cause()).isEqualTo(PlateSetCause.PARTIAL);
            assertThat(adopted.cost()).isEqualByComparingTo("600000");
        }
    }

    @Test
    @DisplayName("D3: no adoption of new plates at another warehouse, of another set's remake, nor by a retired or "
            + "non-PARTIAL set")
    void adoptionRefused() {
        PlateSet base = kept();
        PlateSet partial = partialOn(base.id());
        PlateSet atWarehouse = PlateSet.born(UUID.randomUUID(), "FLEXO", false, 4, new BigDecimal("225000"),
                PlateSetCause.REMAKE_PRODUCER, true, null, base.id(), BY, NOW);
        PlateSet otherRemake = PlateSet.born(UUID.randomUUID(), "FLEXO", false, 4, new BigDecimal("225000"),
                PlateSetCause.REMAKE_WORN, false, null, UUID.randomUUID(), BY, NOW);
        PlateSet remade = PlateSet.born(UUID.randomUUID(), "FLEXO", false, 4, new BigDecimal("225000"),
                PlateSetCause.REMAKE_WORN, false, null, base.id(), BY, NOW);
        assertThatThrownBy(() -> partial.baseAdopted(atWarehouse)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> partial.baseAdopted(otherRemake)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> partial.retired(PlateRetiredKind.REPLACED, null, BY, NOW).baseAdopted(remade))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> kept().baseAdopted(remade)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("D3: who pays a revision's full set follows why its base was retired; a replaced base was made again")
    void fullSetCausesByBaseRetirement() {
        assertThat(PlateRetiredKind.WORN.fullSetCauses()).containsExactly(PlateSetCause.REMAKE_WORN);
        assertThat(PlateRetiredKind.DAMAGED_OR_LOST_BY_WORKSHOP.fullSetCauses())
                .containsExactly(PlateSetCause.REMAKE_WORKSHOP);
        assertThat(PlateRetiredKind.OTHER.fullSetCauses())
                .containsExactly(PlateSetCause.REMAKE_WORN, PlateSetCause.REMAKE_WORKSHOP);
        assertThat(PlateRetiredKind.SKU_RETIRED.fullSetCauses())
                .containsExactly(PlateSetCause.REMAKE_WORN, PlateSetCause.REMAKE_WORKSHOP);
        assertThat(PlateRetiredKind.REPLACED.fullSetCauses()).isEmpty();
    }

    @Test
    @DisplayName("SOAT-CODE-13 N2: a retired set never made hands its making to the set made in its place, carrying "
            + "the same order; nothing else gives a retired or made set's fee away")
    void aRetiredSetNeverMadeHandsItsFeeOver() {
        UUID order = UUID.randomUUID();
        PlateSet carried = kept().feeRecorded(order);
        PlateSet retired = carried.retired(PlateRetiredKind.OTHER, "film damaged", BY, NOW);
        PlateSet remade = PlateSet.born(UUID.randomUUID(), "FLEXO", false, 4, new BigDecimal("375000"),
                PlateSetCause.REMAKE_WORN, false, null, retired.id(), BY, NOW).feeRecorded(order);

        PlateSet handed = retired.feeHandedOver(remade);
        assertThat(handed.feeOrderId()).isNull();
        assertThat(handed.feeState()).isEqualTo(PlateFeeState.OWED);
        assertThat(handed.status()).isEqualTo(PlateSetStatus.RETIRED);

        PlateSet elsewhere = PlateSet.born(UUID.randomUUID(), "FLEXO", false, 4, new BigDecimal("375000"),
                PlateSetCause.REMAKE_WORN, false, null, retired.id(), BY, NOW).feeRecorded(UUID.randomUUID());
        assertThatThrownBy(() -> retired.feeHandedOver(elsewhere)).as("another order")
                .isInstanceOf(IllegalStateException.class);
        PlateSet stranger = kept().feeRecorded(order);
        assertThatThrownBy(() -> retired.feeHandedOver(stranger)).as("not made in its place")
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> carried.feeHandedOver(remade)).as("not retired")
                .isInstanceOf(IllegalStateException.class);
        PlateSet madeThenRetired = carried.made(WAREHOUSE_A, TODAY).retired(PlateRetiredKind.WORN, "worn", BY, NOW);
        assertThatThrownBy(() -> madeThenRetired.feeHandedOver(remade)).as("made: the order owes it for good")
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(madeThenRetired::feeReleased).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("SOAT-CODE-14 M3, SOAT-CODE-15 P1: a made set whose order was cancelled with a fee short of it becomes "
            + "the company's for the difference - BORNE, no fee order; above 0 and at most its cost; a set not made, or "
            + "not carried, is not")
    void aMadeSetIsBorneAfterItsOrdersCancellation() {
        UUID order = UUID.randomUUID();
        PlateSet made = kept().feeRecorded(order).made(WAREHOUSE_A, TODAY);

        PlateSet borne = made.borneAfterCancellation(new BigDecimal("1100000"));
        assertThat(borne.feeState()).isEqualTo(PlateFeeState.BORNE);
        assertThat(borne.companyBorne()).isTrue();
        assertThat(borne.feeOrderId()).isNull();
        assertThat(borne.madeOn()).isEqualTo(TODAY);
        assertThat(made.borneAfterCancellation(new BigDecimal("1500000")).feeState()).isEqualTo(PlateFeeState.BORNE);

        assertThatThrownBy(() -> made.borneAfterCancellation(BigDecimal.ZERO)).as("nothing borne: the order stays")
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> made.borneAfterCancellation(new BigDecimal("1500001"))).as("more than it cost")
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> kept().feeRecorded(order).borneAfterCancellation(BigDecimal.ONE))
                .as("not made: given back instead").isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> borne.borneAfterCancellation(BigDecimal.ONE)).as("not carried")
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("SOAT-CODE-15 P1: one cancellation fee over several sets covers the largest cost first, each in full "
            + "before the next; the company bears the rest; a fee at or above them all leaves nothing borne")
    void aCancellationFeeCoversTheLargestSetFirst() {
        UUID order = UUID.randomUUID();
        PlateSet big = withCost("3000000").feeRecorded(order).made(WAREHOUSE_A, TODAY);
        PlateSet mid = withCost("1500000").feeRecorded(order).made(WAREHOUSE_A, TODAY);
        PlateSet small = withCost("500000").feeRecorded(order).made(WAREHOUSE_A, TODAY);
        List<PlateSet> made = List.of(small, big, mid);

        assertThat(PlateSet.uncoveredByCancellationFee(made, new BigDecimal("3400000"))).as("big covered, mid in part")
                .containsExactly(Map.entry(mid.id(), new BigDecimal("1100000")),
                        Map.entry(small.id(), new BigDecimal("500000")));
        assertThat(PlateSet.uncoveredByCancellationFee(made, BigDecimal.ZERO)).as("nothing kept: every set whole")
                .containsExactly(Map.entry(big.id(), new BigDecimal("3000000")),
                        Map.entry(mid.id(), new BigDecimal("1500000")),
                        Map.entry(small.id(), new BigDecimal("500000")));
        assertThat(PlateSet.uncoveredByCancellationFee(made, null)).hasSize(3);
        assertThat(PlateSet.uncoveredByCancellationFee(made, new BigDecimal("5000000"))).as("fee = the plates' cost")
                .isEmpty();
        assertThat(PlateSet.uncoveredByCancellationFee(made, new BigDecimal("9000000"))).isEmpty();
    }

    private static PlateSet withCost(String cost) {
        return PlateSet.born(UUID.randomUUID(), "FLEXO", false, 4, new BigDecimal(cost).divide(BigDecimal.valueOf(4)),
                PlateSetCause.NEW_DESIGN, false, UUID.randomUUID(), null, BY, NOW);
    }

    @Test
    @DisplayName("SOAT-CODE-14 U3: a quote or order agreed by the keep-until day stands on expired plates while it has "
            + "a batch to produce - an earlier batch run does not keep it out; agreed the day after, or nothing left to "
            + "produce, it does not")
    void anExpiryClaimStandsWhileABatchIsLeft() {
        LocalDate until = TODAY.minusDays(1);
        assertThat(new PlateSet.ExpiryClaim(until, until, true, true, true).stands()).as("agreed on the last day")
                .isTrue();
        assertThat(new PlateSet.ExpiryClaim(until, until.plusDays(1), true, true, true).stands()).isFalse();
        assertThat(new PlateSet.ExpiryClaim(until, until, true, true, false).stands()).as("no batch left").isFalse();
        assertThat(new PlateSet.ExpiryClaim(until, until, false, true, true).stands()).as("not live").isFalse();
        assertThat(new PlateSet.ExpiryClaim(until, until, true, false, true).stands()).as("prints nothing with it")
                .isFalse();
        assertThat(new PlateSet.ExpiryClaim(null, until, true, true, true).stands()).as("no keep-until day").isFalse();
        assertThat(new PlateSet.ExpiryClaim(until, null, true, true, true).stands()).as("not found").isFalse();
    }
}
