package com.stockflow.order.internal.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the coordinator may choose for a design's plates at its approval (KE-HOACH 3.11.4; LUONG-NGHIEP-VU 4.1).
 */
class PlateOptionsTest {

    private static final Instant NOW = Instant.parse("2026-12-15T03:00:00Z");

    private static PlateSet keptSet() {
        return PlateSet.born(UUID.randomUUID(), "FLEXO", false, 4, new BigDecimal("1500000"), PlateSetCause.NEW_DESIGN,
                false, UUID.randomUUID(), null, UUID.randomUUID(), NOW);
    }

    @Test
    @DisplayName("a method whose plates are made for every run: PER_RUN only")
    void perRun() {
        PlateOptions options = PlateOptions.of(true, true, null);
        assertThat(options.allowed()).containsExactly(PlateChoice.PER_RUN);
        assertThat(options.refused()).containsEntry(PlateChoice.NEW, "PER_RUN_METHOD")
                .containsEntry(PlateChoice.REUSE_PARENT, "PER_RUN_METHOD");
    }

    @Test
    @DisplayName("a new design of a kept method: NEW only")
    void newDesign() {
        PlateOptions options = PlateOptions.of(false, false, null);
        assertThat(options.allowed()).containsExactly(PlateChoice.NEW);
        assertThat(options.refused()).containsEntry(PlateChoice.REUSE_PARENT, "NOT_A_REVISION")
                .containsEntry(PlateChoice.PARTIAL, "NOT_A_REVISION").containsEntry(PlateChoice.PER_RUN, "KEPT_METHOD");
    }

    @Test
    @DisplayName("a revision whose parent has no set: NEW only")
    void parentWithoutSet() {
        assertThat(PlateOptions.of(false, true, null).refused()).containsEntry(PlateChoice.REUSE_PARENT,
                "PARENT_HAS_NO_SET");
    }

    @Test
    @DisplayName("a revision whose parent's kept set is not made: reuse it, but not in part")
    void parentNotMade() {
        PlateOptions options = PlateOptions.of(false, true, new PlateOptions.ParentSet(keptSet(), false));
        assertThat(options.allowed()).containsExactly(PlateChoice.NEW, PlateChoice.REUSE_PARENT);
        assertThat(options.refused()).containsEntry(PlateChoice.PARTIAL, "PARENT_SET_NOT_MADE");
    }

    @Test
    @DisplayName("a revision whose parent's kept set is in use: all three; expired or retired: NEW only")
    void parentInUse() {
        PlateSet made = keptSet().made(UUID.randomUUID(), LocalDate.of(2026, 12, 1));
        assertThat(PlateOptions.of(false, true, new PlateOptions.ParentSet(made, false)).allowed())
                .containsExactly(PlateChoice.NEW, PlateChoice.REUSE_PARENT, PlateChoice.PARTIAL);
        assertThat(PlateOptions.of(false, true, new PlateOptions.ParentSet(made, true)).refused())
                .containsEntry(PlateChoice.REUSE_PARENT, "PARENT_SET_EXPIRED")
                .containsEntry(PlateChoice.PARTIAL, "PARENT_SET_EXPIRED");
        PlateSet retired = made.retired(PlateRetiredKind.WORN, "mòn", UUID.randomUUID(), NOW);
        assertThat(PlateOptions.of(false, true, new PlateOptions.ParentSet(retired, false)).refused())
                .containsEntry(PlateChoice.REUSE_PARENT, "PARENT_SET_RETIRED");
    }

    @Test
    @DisplayName("a revision whose parent prints with plates made for every run cannot reuse them")
    void parentPerRun() {
        PlateSet perRun = PlateSet.born(UUID.randomUUID(), "SCREEN", true, 2, new BigDecimal("400000"),
                PlateSetCause.PER_RUN, false, UUID.randomUUID(), null, UUID.randomUUID(), NOW);
        assertThat(PlateOptions.of(false, true, new PlateOptions.ParentSet(perRun, false)).refused())
                .containsEntry(PlateChoice.REUSE_PARENT, "PARENT_SET_PER_RUN");
    }

    @Test
    @DisplayName("D3: a parent printing with a PARTIAL set whose base is retired prints nothing: neither reused nor built "
            + "on")
    void parentPartialOnARetiredBase() {
        PlateSet partial = PlateSet.born(UUID.randomUUID(), "FLEXO", false, 1, new BigDecimal("600000"),
                PlateSetCause.PARTIAL, false, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), NOW)
                .made(UUID.randomUUID(), LocalDate.of(2026, 12, 1));
        PlateOptions options = PlateOptions.of(false, true, new PlateOptions.ParentSet(partial, false, true));
        assertThat(options.allowed()).containsExactly(PlateChoice.NEW);
        assertThat(options.refused()).containsEntry(PlateChoice.REUSE_PARENT, "PARENT_SET_BASE_RETIRED")
                .containsEntry(PlateChoice.PARTIAL, "PARENT_SET_BASE_RETIRED");
        assertThat(PlateOptions.of(false, true, new PlateOptions.ParentSet(partial, false)).allowed())
                .as("its base live").containsExactly(PlateChoice.NEW, PlateChoice.REUSE_PARENT, PlateChoice.PARTIAL);
    }
}
