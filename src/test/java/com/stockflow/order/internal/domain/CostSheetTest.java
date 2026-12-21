package com.stockflow.order.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.assertj.core.api.ThrowableAssert;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A cost sheet (ADR-0021; BR-Q02 ... BR-Q04): what it accepts, how a quantity reads its cost, how it is replaced. */
class CostSheetTest {

    /** 10:00 in Vietnam on 15 December 2026. */
    private static final Instant NOW = Instant.parse("2026-12-15T03:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 15);
    private static final UUID SKU_ID = UUID.randomUUID();
    private static final UUID CUSTOMER = UUID.randomUUID();
    private static final UUID ACCOUNTANT = UUID.randomUUID();

    static CostBreak brk(int minCartons, long unitCost) {
        return new CostBreak(minCartons, BigDecimal.valueOf(unitCost));
    }

    static CostSheet sheet(LocalDate from, LocalDate until, Instant at, CostBreak... breaks) {
        return CostSheet.enter(UUID.randomUUID(), new CostSheet.Entry(SKU_ID, "LY-1", CUSTOMER, from, until,
                List.of(breaks), null, null, ACCOUNTANT, at));
    }

    static CostSheet sheet(CostBreak... breaks) {
        return sheet(TODAY, TODAY.plusDays(90), NOW, breaks);
    }

    static void refused(ThrowableAssert.ThrowingCallable call, ErrorCode code, String field) {
        assertThatThrownBy(call).isInstanceOf(BusinessException.class).satisfies(ex -> {
            BusinessException refusal = (BusinessException) ex;
            assertThat(refusal.errorCode()).isEqualTo(code);
            assertThat(refusal.fieldErrors()).extracting(FieldError::field).containsExactly(field);
        });
    }

    @Test
    @DisplayName("A typed sheet is ACTIVE, ENTERED, its breaks sorted by carton count")
    void entered() {
        CostSheet sheet = sheet(brk(50, 900), brk(1, 1000), brk(10, 950));

        assertThat(sheet.status()).isEqualTo(CostSheet.Status.ACTIVE);
        assertThat(sheet.origin()).isEqualTo(CostSheet.Origin.ENTERED);
        assertThat(sheet.enteredBy()).isEqualTo(ACCOUNTANT);
        assertThat(sheet.breaks()).extracting(CostBreak::minCartons).containsExactly(1, 10, 50);
    }

    @Test
    @DisplayName("1 to 10 breaks, each at its own carton count, from 1 to 1,000,000 cartons, a whole cost above 0")
    void breaks() {
        refused(() -> sheet(), ErrorCode.COST_SHEET_BREAKS_INVALID, "breaks");
        List<CostBreak> eleven = new ArrayList<>();
        for (int i = 1; i <= 11; i++) {
            eleven.add(brk(i, 1000));
        }
        refused(() -> sheet(eleven.toArray(CostBreak[]::new)), ErrorCode.COST_SHEET_BREAKS_INVALID, "breaks");
        assertThat(sheet(eleven.subList(0, 10).toArray(CostBreak[]::new)).breaks()).hasSize(10);
        refused(() -> sheet(brk(5, 1000), brk(5, 900)), ErrorCode.COST_SHEET_BREAKS_INVALID, "breaks.minCartons");
        refused(() -> brk(0, 1000), ErrorCode.COST_SHEET_BREAKS_INVALID, "breaks.minCartons");
        refused(() -> brk(1_000_001, 1000), ErrorCode.COST_SHEET_BREAKS_INVALID, "breaks.minCartons");
        assertThat(brk(1_000_000, 1).minCartons()).isEqualTo(1_000_000);
        refused(() -> brk(1, 0), ErrorCode.COST_SHEET_BREAKS_INVALID, "breaks.unitCost");
        refused(() -> brk(1, -5), ErrorCode.COST_SHEET_BREAKS_INVALID, "breaks.unitCost");
        refused(() -> new CostBreak(1, new BigDecimal("999.5")), ErrorCode.COST_SHEET_BREAKS_INVALID,
                "breaks.unitCost");
        refused(() -> new CostBreak(1, null), ErrorCode.COST_SHEET_BREAKS_INVALID, "breaks.unitCost");
        assertThat(new CostBreak(1, new BigDecimal("1000.00")).unitCost()).isEqualTo(new BigDecimal("1000"));
    }

    @Test
    @DisplayName("It ends on or after it starts, and starts on or before the Vietnam day it is entered and ends on or "
            + "after it")
    void validity() {
        refused(() -> sheet(TODAY, TODAY.minusDays(1), NOW, brk(1, 1000)), ErrorCode.COST_SHEET_VALIDITY_INVALID,
                "validUntil");
        assertThat(sheet(TODAY, TODAY, NOW, brk(1, 1000)).validUntil()).isEqualTo(TODAY);
        refused(() -> sheet(TODAY.plusDays(1), TODAY.plusDays(9), NOW, brk(1, 1000)),
                ErrorCode.COST_SHEET_VALIDITY_INVALID, "validFrom");
        // 00:30 on 16 December in Vietnam is still 15 December in UTC: the Vietnam day counts.
        Instant justAfterMidnight = Instant.parse("2026-12-15T17:30:00Z");
        assertThat(sheet(TODAY.plusDays(1), TODAY.plusDays(9), justAfterMidnight, brk(1, 1000)).validFrom())
                .isEqualTo(TODAY.plusDays(1));
        // SOAT-CODE-1 F2: a sheet already ended would supersede the one in force and leave the SKU without a cost.
        refused(() -> sheet(TODAY.minusDays(40), TODAY.minusDays(1), NOW, brk(1, 1000)),
                ErrorCode.COST_SHEET_VALIDITY_INVALID, "validUntil");
        refused(() -> sheet(TODAY.minusDays(1), TODAY, justAfterMidnight, brk(1, 1000)),
                ErrorCode.COST_SHEET_VALIDITY_INVALID, "validUntil");
        assertThat(sheet(TODAY.minusDays(40), TODAY.minusDays(1), NOW.minusSeconds(40L * 86_400), brk(1, 1000))
                .isValidOn(TODAY)).as("a sheet entered back then that has ended since does not price").isFalse();
        refused(() -> sheet(null, TODAY, NOW, brk(1, 1000)), ErrorCode.COST_SHEET_VALIDITY_INVALID, "validFrom");
        assertThat(CostSheet.defaultValidUntil(TODAY, 30)).isEqualTo(TODAY.plusDays(30));
    }

    @Test
    @DisplayName("A quantity reads the break at or below it - between two the lower one; below the lowest none")
    void costAt() {
        CostSheet sheet = sheet(brk(10, 1000), brk(50, 900), brk(200, 800));

        assertThat(sheet.costAt(9)).isEmpty();
        assertThat(sheet.costAt(10)).contains(brk(10, 1000));
        assertThat(sheet.costAt(49)).contains(brk(10, 1000));
        assertThat(sheet.costAt(50)).contains(brk(50, 900));
        assertThat(sheet.costAt(199)).contains(brk(50, 900));
        assertThat(sheet.costAt(1_000_000)).contains(brk(200, 800));
        assertThat(sheet.hasBreakAt(50)).isTrue();
        assertThat(sheet.hasBreakAt(51)).isFalse();
    }

    @Test
    @DisplayName("Why a tier has no cost: no sheet, a sheet past its last day, a quantity below the lowest break")
    void missing() {
        CostSheet sheet = sheet(TODAY, TODAY.plusDays(10), NOW, brk(10, 1000));

        assertThat(CostSheet.read(Optional.empty(), 10, TODAY).missing()).isEqualTo(CostSheet.MissingCost.NO_COST);
        assertThat(CostSheet.read(Optional.of(sheet), 10, TODAY.plusDays(11)).missing())
                .isEqualTo(CostSheet.MissingCost.COST_EXPIRED);
        assertThat(CostSheet.read(Optional.of(sheet), 9, TODAY).missing())
                .isEqualTo(CostSheet.MissingCost.BELOW_LOWEST_BREAK);
        CostSheet.CostReading found = CostSheet.read(Optional.of(sheet), 10, TODAY.plusDays(10));
        assertThat(found.found()).isTrue();
        assertThat(found.costBreak()).isEqualTo(brk(10, 1000));
    }

    @Test
    @DisplayName("A newer sheet of the same SKU supersedes it once; a superseded sheet prices nothing")
    void supersede() {
        CostSheet old = sheet(brk(1, 1000));
        CostSheet newer = sheet(brk(1, 1100));
        Instant later = NOW.plusSeconds(60);

        old.supersede(newer, later);

        assertThat(old.status()).isEqualTo(CostSheet.Status.SUPERSEDED);
        assertThat(old.supersededById()).isEqualTo(newer.id());
        assertThat(old.supersededAt()).isEqualTo(later);
        assertThat(old.isValidOn(TODAY)).isFalse();
        assertThat(CostSheet.read(Optional.of(old), 1, TODAY).missing()).isEqualTo(CostSheet.MissingCost.NO_COST);
        assertThatThrownBy(() -> old.supersede(sheet(brk(1, 1200)), later))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.COST_SHEET_SUPERSEDED);
    }

    @Test
    @DisplayName("Extended: same SKU, breaks and costs, a new validity from today, EXTENDED from this sheet, by whoever "
            + "clicked; an expired sheet may be, a superseded one may not")
    void extend() {
        CostSheet expired = sheet(TODAY.minusDays(40), TODAY.minusDays(1), NOW.minusSeconds(40L * 86_400),
                brk(1, 1000), brk(50, 900));
        UUID clicker = UUID.randomUUID();

        CostSheet extended = expired.extend(UUID.randomUUID(), TODAY, TODAY.plusDays(30), clicker, NOW);

        assertThat(extended.status()).isEqualTo(CostSheet.Status.ACTIVE);
        assertThat(extended.origin()).isEqualTo(CostSheet.Origin.EXTENDED);
        assertThat(extended.sourceSheetId()).isEqualTo(expired.id());
        assertThat(extended.copiedForPlateSetId()).isNull();
        assertThat(extended.customerSkuId()).isEqualTo(SKU_ID);
        assertThat(extended.sku()).isEqualTo("LY-1");
        assertThat(extended.enteredBy()).isEqualTo(clicker);
        assertThat(extended.enteredAt()).isEqualTo(NOW);
        assertThat(extended.validFrom()).isEqualTo(TODAY);
        assertThat(extended.validUntil()).isEqualTo(TODAY.plusDays(30));
        assertThat(extended.breaks()).containsExactly(brk(1, 1000), brk(50, 900));
        assertThat(extended.isValidOn(TODAY)).isTrue();

        CostSheet active = sheet(brk(1, 1000));
        active.supersede(sheet(brk(1, 1100)), NOW);
        assertThatThrownBy(() -> active.extend(UUID.randomUUID(), TODAY, TODAY.plusDays(30), clicker, NOW))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.COST_SHEET_SUPERSEDED);
    }

    @Test
    @DisplayName("An extension never shortens (SOAT-CODE-5 F1): ending on or before the sheet's own last day is refused "
            + "COST_SHEET_EXTENSION_NOT_LATER with that day, and the sheet stays in force; a day later is an extension")
    void extensionNeverShortens() {
        CostSheet longSheet = sheet(TODAY.minusDays(5), TODAY.plusDays(180), NOW.minusSeconds(5L * 86_400),
                brk(1, 1000));
        UUID clicker = UUID.randomUUID();
        for (LocalDate until : List.of(TODAY.plusDays(30), TODAY.plusDays(180))) {
            assertThatThrownBy(() -> longSheet.extend(UUID.randomUUID(), TODAY, until, clicker, NOW))
                    .isInstanceOf(BusinessException.class).satisfies(ex -> {
                        BusinessException refusal = (BusinessException) ex;
                        assertThat(refusal.errorCode()).isEqualTo(ErrorCode.COST_SHEET_EXTENSION_NOT_LATER);
                        assertThat(refusal.details()).containsEntry("validUntil", TODAY.plusDays(180).toString());
                    });
        }
        assertThat(longSheet.status()).isEqualTo(CostSheet.Status.ACTIVE);
        assertThat(longSheet.extend(UUID.randomUUID(), TODAY, TODAY.plusDays(181), clicker, NOW).validUntil())
                .isEqualTo(TODAY.plusDays(181));
    }

    @Test
    @DisplayName("Copied for a revision: the new SKU, the same breaks, costs and last day, from the copy's day, nobody's "
            + "entry, naming the plate set; never from a sheet past its last day or replaced")
    void copiedFor() {
        CostSheet parent = sheet(TODAY.minusDays(10), TODAY.plusDays(12), NOW.minusSeconds(10L * 86_400),
                brk(1, 1500), brk(100, 1300));
        UUID revision = UUID.randomUUID();
        UUID set = UUID.randomUUID();
        UUID owner = UUID.randomUUID();

        CostSheet copy = parent.copiedFor(UUID.randomUUID(), revision, "LY-2", owner, set, NOW);

        assertThat(copy.origin()).isEqualTo(CostSheet.Origin.COPIED_FROM_PARENT);
        assertThat(copy.sourceSheetId()).isEqualTo(parent.id());
        assertThat(copy.copiedForPlateSetId()).isEqualTo(set);
        assertThat(copy.customerSkuId()).isEqualTo(revision);
        assertThat(copy.sku()).isEqualTo("LY-2");
        assertThat(copy.customerId()).isEqualTo(owner);
        assertThat(copy.enteredBy()).isNull();
        assertThat(copy.validFrom()).isEqualTo(TODAY);
        assertThat(copy.validUntil()).isEqualTo(TODAY.plusDays(12));
        assertThat(copy.breaks()).containsExactly(brk(1, 1500), brk(100, 1300));
        assertThat(copy.isValidOn(TODAY)).isTrue();

        Instant afterItsLastDay = NOW.plusSeconds(13L * 86_400);
        assertThatThrownBy(() -> parent.copiedFor(UUID.randomUUID(), revision, "LY-2", owner, set, afterItsLastDay))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).errorCode())
                .isEqualTo(ErrorCode.COST_SHEET_VALIDITY_INVALID);
        assertThatThrownBy(() -> parent.copiedFor(UUID.randomUUID(), SKU_ID, "LY-1", CUSTOMER, set, NOW))
                .isInstanceOf(IllegalArgumentException.class);
        parent.supersede(sheet(brk(1, 1600)), NOW);
        assertThatThrownBy(() -> parent.copiedFor(UUID.randomUUID(), revision, "LY-2", owner, set, NOW))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.COST_SHEET_SUPERSEDED);
    }
}
