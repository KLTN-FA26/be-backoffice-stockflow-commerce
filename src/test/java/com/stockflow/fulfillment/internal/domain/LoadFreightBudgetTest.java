package com.stockflow.fulfillment.internal.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The budget of a trip (VC-11; HOP-DONG-API §1.9, the worked example of §1.13). */
class LoadFreightBudgetTest {

    private static final UUID ORDER = UUID.randomUUID();
    private static final UUID OTHER_ORDER = UUID.randomUUID();
    private static final UUID LINE_A = UUID.randomUUID();
    private static final UUID LINE_B = UUID.randomUUID();
    private static final UUID LINE_LEGACY = UUID.randomUUID();
    /** §1.13: B = 3 300 000 over 36 m³; A's carton 0.08 m³, B's 0.12 m³. */
    private static final Map<UUID, BigDecimal> BUDGETS = Map.of(LINE_A, new BigDecimal("7333.3333"),
            LINE_B, new BigDecimal("11000.0000"));

    private static List<LoadFreightBudget.Carton> cartons(UUID order, UUID line, int n) {
        List<LoadFreightBudget.Carton> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(new LoadFreightBudget.Carton(order, line));
        }
        return out;
    }

    @Test
    @DisplayName("§1.13: batch 1's vehicle (A150, B60) is budgeted 1 760 000, rounded once at the end")
    void theWorkedExample() {
        List<LoadFreightBudget.Carton> onVehicle = new ArrayList<>(cartons(ORDER, LINE_A, 150));
        onVehicle.addAll(cartons(ORDER, LINE_B, 60));

        LoadFreightBudget budget = LoadFreightBudget.of(onVehicle, BUDGETS);

        // 150 x 7 333.3333 = 1 099 999.995; + 660 000 = 1 759 999.995 -> 1 760 000 (HALF_UP, once).
        assertThat(budget.budget()).isEqualByComparingTo("1760000");
        assertThat(budget.budget().scale()).isZero();
        assertThat(budget.status()).isEqualTo(LoadFreightBudget.Status.FULL);
        assertThat(budget.cartons()).isEqualTo(210);
        assertThat(budget.cartonsWithoutBudget()).isZero();
        assertThat(budget.checked()).isTrue();
        assertThat(budget.orders()).singleElement().satisfies(o -> {
            assertThat(o.orderId()).isEqualTo(ORDER);
            assertThat(o.cartons()).isEqualTo(210);
            assertThat(o.budget()).isEqualByComparingTo("1760000");
        });
    }

    @Test
    @DisplayName("cartons without a budget count 0 and make it PARTIAL - recorded, but not checked (review fix "
            + "2026-12-01, replacing O-9's 'the check still runs')")
    void partial() {
        List<LoadFreightBudget.Carton> onVehicle = new ArrayList<>(cartons(ORDER, LINE_B, 10));
        onVehicle.addAll(cartons(OTHER_ORDER, LINE_LEGACY, 5));
        onVehicle.add(new LoadFreightBudget.Carton(OTHER_ORDER, null));

        LoadFreightBudget budget = LoadFreightBudget.of(onVehicle, BUDGETS);

        assertThat(budget.budget()).isEqualByComparingTo("110000");
        assertThat(budget.status()).isEqualTo(LoadFreightBudget.Status.PARTIAL);
        assertThat(budget.cartonsWithoutBudget()).isEqualTo(6);
        assertThat(budget.checked()).isFalse();
        assertThat(budget.orders()).hasSize(2);
        assertThat(budget.orders().get(1).budget()).as("an order none of whose cartons has a budget").isNull();
    }

    @Test
    @DisplayName("NONE: no carton has a budget (orders converted before the change), or nothing is on board - not checked")
    void none() {
        LoadFreightBudget legacy = LoadFreightBudget.of(cartons(ORDER, LINE_LEGACY, 8), BUDGETS);
        assertThat(legacy.status()).isEqualTo(LoadFreightBudget.Status.NONE);
        assertThat(legacy.budget()).isNull();
        assertThat(legacy.checked()).isFalse();
        assertThat(legacy.cartonsWithoutBudget()).isEqualTo(8);

        LoadFreightBudget empty = LoadFreightBudget.of(List.of(), BUDGETS);
        assertThat(empty.status()).isEqualTo(LoadFreightBudget.Status.NONE);
        assertThat(empty.budget()).isNull();
    }

    @Test
    @DisplayName("several orders sharing the vehicle: the sum of each one's share")
    void sharedVehicle() {
        List<LoadFreightBudget.Carton> onVehicle = new ArrayList<>(cartons(ORDER, LINE_A, 3));
        onVehicle.addAll(cartons(OTHER_ORDER, LINE_B, 2));

        LoadFreightBudget budget = LoadFreightBudget.of(onVehicle, BUDGETS);

        // 3 x 7 333.3333 = 21 999.9999; + 22 000 = 43 999.9999 -> 44 000
        assertThat(budget.budget()).isEqualByComparingTo("44000");
        assertThat(budget.orders()).extracting(LoadFreightBudget.OrderBudget::budget)
                .usingComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .containsExactly(new BigDecimal("22000"), new BigDecimal("22000"));
    }

    @Test
    @DisplayName("a budget exactly when the status is not NONE")
    void invariant() {
        assertThatThrownBy(() -> new LoadFreightBudget(BigDecimal.ONE, LoadFreightBudget.Status.NONE, 1, 1, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LoadFreightBudget(null, LoadFreightBudget.Status.FULL, 1, 0, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
