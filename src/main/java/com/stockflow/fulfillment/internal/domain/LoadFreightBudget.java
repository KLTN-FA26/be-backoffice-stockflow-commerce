package com.stockflow.fulfillment.internal.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * <b>The budget of a trip</b> (VC-11; HOP-DONG-API §1.9): the part of the quotes' shipping budgets that the goods on one
 * vehicle stand for. Each order line carries the budget of one of its cartons, fixed when its quote was sent
 * ({@code b_i = B × v_i / V}, the carton's share of the quote's budget by volume); summing it over the cartons on the
 * vehicle gives the budget share of exactly what this vehicle carries - for one order, and for several orders sharing
 * the vehicle alike, without asking how they were combined.
 *
 * <p>Rounded once, to whole VND, here ({@code HALF_UP}); nothing in between. A carton whose line has no budget (an
 * order converted before budgets existed, a carton that could not be measured) counts 0 and makes the budget
 * {@link Status#PARTIAL}. Only a {@link Status#FULL} budget is checked (review fix 2026-12-01, replacing O-9's "the
 * check still runs"): a PARTIAL one leaves part of the goods out, so any mixed trip would look over budget; it is
 * recorded, not enforced. With no budget at all ({@link Status#NONE}) there is nothing to compare with. Either way the
 * booking goes through: delivery is never blocked for want of a budget.</p>
 *
 * <p>Pure Java; the service reads the cartons on the vehicle and the per-carton budgets and passes them in.</p>
 *
 * @param budget               {@code B_L}, whole VND; null exactly when {@code status} is NONE
 * @param cartons              cartons on the vehicle
 * @param cartonsWithoutBudget of those, the ones whose line has no budget
 * @param orders               per order on the vehicle, in the order first met
 */
public record LoadFreightBudget(BigDecimal budget, Status status, int cartons, int cartonsWithoutBudget,
                                List<OrderBudget> orders) {

    /** Whether every carton on the vehicle has a budget (FULL), some do (PARTIAL) or none (NONE: not checked). */
    public enum Status { FULL, PARTIAL, NONE }

    /** One carton on the vehicle: its order and the order line it carries (null when it names none). */
    public record Carton(UUID orderId, UUID orderLineId) {
        public Carton {
            Objects.requireNonNull(orderId, "orderId");
        }
    }

    /**
     * One order's part of the trip budget, for the screen.
     *
     * @param budget its cartons' budgets summed and rounded to whole VND; null when none of them has one
     */
    public record OrderBudget(UUID orderId, int cartons, BigDecimal budget) { }

    public LoadFreightBudget {
        Objects.requireNonNull(status, "status");
        if ((status == Status.NONE) != (budget == null)) {
            throw new IllegalArgumentException("a budget exactly when the status is not NONE");
        }
        orders = orders == null ? List.of() : List.copyOf(orders);
    }

    /**
     * The budget of the cartons on a vehicle.
     *
     * @param perCartonBudgets the budget of one carton by order line; a line absent has none
     */
    public static LoadFreightBudget of(Collection<Carton> cartons, Map<UUID, BigDecimal> perCartonBudgets) {
        BigDecimal sum = BigDecimal.ZERO;
        int without = 0;
        Map<UUID, int[]> countByOrder = new LinkedHashMap<>();
        Map<UUID, BigDecimal> sumByOrder = new LinkedHashMap<>();
        for (Carton carton : cartons) {
            countByOrder.computeIfAbsent(carton.orderId(), k -> new int[1])[0]++;
            BigDecimal perCarton = carton.orderLineId() == null ? null : perCartonBudgets.get(carton.orderLineId());
            if (perCarton == null) {
                without++;
                continue;
            }
            sum = sum.add(perCarton);
            sumByOrder.merge(carton.orderId(), perCarton, BigDecimal::add);
        }
        int total = cartons.size();
        Status status = total == 0 || without == total ? Status.NONE : without == 0 ? Status.FULL : Status.PARTIAL;
        List<OrderBudget> orders = new ArrayList<>();
        countByOrder.forEach((orderId, n) -> {
            BigDecimal ofOrder = sumByOrder.get(orderId);
            orders.add(new OrderBudget(orderId, n[0], ofOrder == null ? null : whole(ofOrder)));
        });
        return new LoadFreightBudget(status == Status.NONE ? null : whole(sum), status, total, without, orders);
    }

    /** Whether the trip's price is checked against its budget: every carton on it has one (FULL). */
    public boolean checked() {
        return status == Status.FULL;
    }

    private static BigDecimal whole(BigDecimal amount) {
        return amount.setScale(0, RoundingMode.HALF_UP);
    }
}
