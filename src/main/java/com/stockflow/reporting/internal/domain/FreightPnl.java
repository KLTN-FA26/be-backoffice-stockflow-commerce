package com.stockflow.reporting.internal.domain;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The freight P&L of a period (VC-15; HOP-DONG-API §1.12): per order, the shipping fee the customer was charged set
 * against what the vehicles that carried its cartons were booked at. Pure: the figures come in, the rows and totals go
 * out, and every formula of §1.12 lives here and nowhere else.
 *
 * <p><b>The fee is spread over the order's cartons, not over its loads.</b> An order delivered in batches pays one
 * shipping fee for all of them, so a period that saw only one batch leave earned only that batch's part of the fee:
 * {@code feeAllocated = fee × W_period / W_total}, where {@code W} weighs each carton by its line's budget per carton
 * when every line has one (VC-11: the budget is the carton's share of the vehicles by volume, so a bulky carton earns
 * more of the fee) and by 1 otherwise (an order converted before budgets existed: every carton alike). Comparing the
 * whole fee with one batch's vehicle would show a profit on the first trip and a loss on every later one.</p>
 *
 * <p><b>Each carton earns its share of the fee once</b> (review fix 2026-12-01). Goods that came back and were delivered
 * again travel twice, but the customer paid for one delivery: the cartons of a redelivery pick are left out of
 * {@code W_period} (their trip's cost still counts - that is the loss the redelivery made), and an order line's cartons
 * count at most up to its net cartons over every period, those that left before the period included. So the fee
 * allocated to an order over any run of periods never exceeds the fee, however its goods travelled.</p>
 *
 * <p><b>The cost is the vehicles' price shared by room.</b> Each load's booked price (excluding VAT, like the fee) is
 * shared out by the share fulfillment computed (volume, or count when a carton has no size). A load booked before the
 * price was recorded is counted as unpriced and adds no cost: its cost is unknown, not zero, and the report says how
 * many such loads it left out rather than hiding them in a margin - and, of those, how many were booked after the
 * change with no price because an API carrier gave none for a trip that is not checked (review fix 2026-12-01), so a
 * gap of the new process is not mistaken for history.</p>
 *
 * <p><b>Rounded once.</b> Each row's amounts are rounded to whole VND ({@code HALF_UP}) once, from unrounded figures;
 * the totals are summed from the unrounded figures and rounded once, so they may differ from the sum of the rows by at
 * most one VND a row. A margin percent is to two decimals, and null when nothing of the fee falls in the period.</p>
 */
public final class FreightPnl {

    /** Whole VND for amounts. */
    static final int AMOUNT_SCALE = 0;
    /** Two decimals for percents. */
    static final int PERCENT_SCALE = 2;
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private FreightPnl() {
    }

    /** How the order's fee was spread over its cartons. */
    public enum WeightBasis {
        /** By each line's budget per carton: every line of the order has one. */
        BUDGET,
        /** One per carton: a line of the order has no budget. */
        CARTONS
    }

    /** How the vehicles were shared out among the orders on them. */
    public enum ShareBasis {
        /** Every load of the order was shared by volume. */
        VOLUME,
        /** At least one was shared by carton count, a carton on it having no size. */
        MIXED
    }

    /**
     * One order on one dispatched load.
     *
     * @param bookedPrice        excluding VAT; null for an unpriced load
     * @param share              the order's part of the load, 0..1, unrounded
     * @param cartonsByOrderLine     the order's cartons on the load by order line
     * @param redeliveredByOrderLine of those, the cartons of a redelivery pick: they earn no share of the fee
     * @param priceUnavailable       no booked price because the carrier gave none after the change (not history)
     */
    public record Carriage(UUID loadId, UUID orderId, BigDecimal bookedPrice, BigDecimal share, boolean shareByCount,
                           Map<UUID, Integer> cartonsByOrderLine, Map<UUID, Integer> redeliveredByOrderLine,
                           boolean priceUnavailable) {

        public Carriage {
            Objects.requireNonNull(loadId, "loadId");
            Objects.requireNonNull(orderId, "orderId");
            share = share == null ? BigDecimal.ZERO : share;
            cartonsByOrderLine = cartonsByOrderLine == null ? Map.of() : Map.copyOf(cartonsByOrderLine);
            redeliveredByOrderLine = redeliveredByOrderLine == null ? Map.of() : Map.copyOf(redeliveredByOrderLine);
        }

        /** A load with no redelivered carton. */
        public Carriage(UUID loadId, UUID orderId, BigDecimal bookedPrice, BigDecimal share, boolean shareByCount,
                        Map<UUID, Integer> cartonsByOrderLine) {
            this(loadId, orderId, bookedPrice, share, shareByCount, cartonsByOrderLine, Map.of());
        }

        /** A load whose missing price, if any, is of before the change. */
        public Carriage(UUID loadId, UUID orderId, BigDecimal bookedPrice, BigDecimal share, boolean shareByCount,
                        Map<UUID, Integer> cartonsByOrderLine, Map<UUID, Integer> redeliveredByOrderLine) {
            this(loadId, orderId, bookedPrice, share, shareByCount, cartonsByOrderLine, redeliveredByOrderLine, false);
        }
    }

    /** One line of an order: its budget per carton (or null) and its cartons ordered less those closed. */
    public record Line(UUID orderLineId, BigDecimal perCartonBudget, int netCartons) {
    }

    /**
     * What one order charged for shipping, excluding VAT.
     *
     * @param shippingFeeExclVat the SHIPPING_FEE line; address-change and redelivery fees are not in it (O-16)
     * @param waived             the part of it waived because goods did not reach the customer
     */
    public record Charge(UUID orderId, BigDecimal shippingFeeExclVat, BigDecimal waived, List<Line> lines) {

        public Charge {
            Objects.requireNonNull(orderId, "orderId");
            shippingFeeExclVat = shippingFeeExclVat == null ? BigDecimal.ZERO : shippingFeeExclVat;
            waived = waived == null ? BigDecimal.ZERO : waived;
            lines = lines == null ? List.of() : List.copyOf(lines);
        }
    }

    /**
     * One order's figures, rounded once.
     *
     * @param fee           the fee the order counts as revenue: its SHIPPING_FEE less what was waived
     * @param feeAllocated  the part of that fee earned by the cartons that left in the period
     * @param marginPercent {@code margin × 100 / feeAllocated}, null when nothing of the fee fell in the period
     * @param loads         loads of the period carrying the order, priced or not
     * @param cartons       the order's cartons on those loads
     * @param unpricedLoads of those loads, the ones with no booked price (no cost counted)
     * @param priceUnavailableLoads of the unpriced loads, those booked after the change whose carrier gave no price;
     *                      the others were booked before the price was recorded
     */
    public record Row(UUID orderId, BigDecimal fee, BigDecimal feeAllocated, BigDecimal cost, BigDecimal margin,
                      BigDecimal marginPercent, int loads, int cartons, int unpricedLoads, WeightBasis weightBasis,
                      ShareBasis shareBasis, int priceUnavailableLoads) {
    }

    /**
     * The period's totals, summed unrounded and rounded once.
     *
     * @param loads         distinct loads carrying the rows' orders
     * @param unpricedLoads of those, the ones with no booked price
     * @param priceUnavailableLoads of the unpriced loads, those booked after the change whose carrier gave no price
     */
    public record Totals(int orders, int loads, int unpricedLoads, BigDecimal feeAllocated, BigDecimal cost,
                         BigDecimal margin, BigDecimal marginPercent, int priceUnavailableLoads) {
    }

    /** The rows, in the order their orders first appear among the carriages, and their totals. */
    public record Result(List<Row> rows, Totals totals) {
    }

    /** {@link #of(Collection, Map, Map)} with nothing delivered before the period. */
    public static Result of(Collection<Carriage> carriages, Map<UUID, Charge> charges) {
        return of(carriages, charges, Map.of());
    }

    /**
     * @param carriages       every order on every load of the period (one per load and order)
     * @param charges         the charges of those orders by order id; an order without one counts a fee of zero
     * @param deliveredBefore by order and order line, the cartons that left for the first time (not redelivered)
     *                        before the period: the part of each line's cartons whose share of the fee is already
     *                        allocated
     */
    public static Result of(Collection<Carriage> carriages, Map<UUID, Charge> charges,
                            Map<UUID, Map<UUID, Integer>> deliveredBefore) {
        Map<UUID, List<Carriage>> byOrder = new LinkedHashMap<>();
        for (Carriage c : carriages) {
            byOrder.computeIfAbsent(c.orderId(), k -> new ArrayList<>()).add(c);
        }
        List<Row> rows = new ArrayList<>(byOrder.size());
        BigDecimal feeAllocatedTotal = BigDecimal.ZERO;
        BigDecimal costTotal = BigDecimal.ZERO;
        Set<UUID> loads = new LinkedHashSet<>();
        Set<UUID> unpriced = new LinkedHashSet<>();
        Set<UUID> unavailable = new LinkedHashSet<>();
        for (Map.Entry<UUID, List<Carriage>> entry : byOrder.entrySet()) {
            UUID orderId = entry.getKey();
            List<Carriage> onLoads = entry.getValue();
            Charge charge = charges.getOrDefault(orderId, new Charge(orderId, null, null, null));

            BigDecimal fee = charge.shippingFeeExclVat().subtract(charge.waived());
            WeightBasis basis = weightBasis(charge.lines());
            Map<UUID, BigDecimal> weights = weights(charge.lines(), basis);
            BigDecimal wTotal = BigDecimal.ZERO;
            for (Line line : charge.lines()) {
                wTotal = wTotal.add(weight(weights, basis, line.orderLineId())
                        .multiply(BigDecimal.valueOf(line.netCartons())));
            }

            // The cartons of the period that earn a share of the fee: not redelivered, by line.
            Map<UUID, Integer> earning = new LinkedHashMap<>();
            BigDecimal cost = BigDecimal.ZERO;
            int cartons = 0;
            boolean byCount = false;
            Set<UUID> orderLoads = new LinkedHashSet<>();
            Set<UUID> orderUnpriced = new LinkedHashSet<>();
            Set<UUID> orderUnavailable = new LinkedHashSet<>();
            for (Carriage c : onLoads) {
                for (Map.Entry<UUID, Integer> line : c.cartonsByOrderLine().entrySet()) {
                    int again = Math.min(line.getValue(), c.redeliveredByOrderLine().getOrDefault(line.getKey(), 0));
                    earning.merge(line.getKey(), line.getValue() - again, Integer::sum);
                    cartons += line.getValue();
                }
                orderLoads.add(c.loadId());
                if (c.bookedPrice() == null) {
                    orderUnpriced.add(c.loadId());
                    if (c.priceUnavailable()) {
                        orderUnavailable.add(c.loadId());
                    }
                } else {
                    cost = cost.add(c.bookedPrice().multiply(c.share()));
                }
                byCount |= c.shareByCount();
            }
            BigDecimal wPeriod = periodWeight(charge.lines(), weights, basis, earning,
                    deliveredBefore.getOrDefault(orderId, Map.of()), wTotal);
            BigDecimal feeAllocated = wTotal.signum() > 0
                    ? fee.multiply(wPeriod).divide(wTotal, MathContext.DECIMAL128)
                    : BigDecimal.ZERO;
            BigDecimal margin = feeAllocated.subtract(cost);

            rows.add(new Row(orderId, amount(fee), amount(feeAllocated), amount(cost), amount(margin),
                    percent(margin, feeAllocated), orderLoads.size(), cartons, orderUnpriced.size(), basis,
                    byCount ? ShareBasis.MIXED : ShareBasis.VOLUME, orderUnavailable.size()));
            feeAllocatedTotal = feeAllocatedTotal.add(feeAllocated);
            costTotal = costTotal.add(cost);
            loads.addAll(orderLoads);
            unpriced.addAll(orderUnpriced);
            unavailable.addAll(orderUnavailable);
        }
        BigDecimal marginTotal = feeAllocatedTotal.subtract(costTotal);
        Totals totals = new Totals(rows.size(), loads.size(), unpriced.size(), amount(feeAllocatedTotal),
                amount(costTotal), amount(marginTotal), percent(marginTotal, feeAllocatedTotal), unavailable.size());
        return new Result(List.copyOf(rows), totals);
    }

    /**
     * {@code W_period}, each carton counted once: a listed line's cartons count only up to its net cartons, those that
     * left before the period first - {@code min(net, before + period) - min(net, before)} - and the whole is capped at
     * what is left of {@code W_total} after the periods before, so the fee allocated over every period never exceeds
     * the fee. A carton of a line the order does not list counts its weight (1 under CARTONS, 0 under BUDGET), within
     * the same overall cap.
     */
    static BigDecimal periodWeight(List<Line> lines, Map<UUID, BigDecimal> weights, WeightBasis basis,
                                   Map<UUID, Integer> earning, Map<UUID, Integer> before, BigDecimal wTotal) {
        Map<UUID, Integer> net = new HashMap<>();
        lines.forEach(l -> net.put(l.orderLineId(), Math.max(0, l.netCartons())));
        BigDecimal wBefore = BigDecimal.ZERO;
        BigDecimal wPeriod = BigDecimal.ZERO;
        Set<UUID> lineIds = new LinkedHashSet<>(earning.keySet());
        lineIds.addAll(before.keySet());
        for (UUID line : lineIds) {
            int prior = Math.max(0, before.getOrDefault(line, 0));
            int now = Math.max(0, earning.getOrDefault(line, 0));
            BigDecimal w = weight(weights, basis, line);
            Integer cap = net.get(line);
            if (cap != null) {
                int priorCounted = Math.min(cap, prior);
                now = Math.min(cap, prior + now) - priorCounted;
                prior = priorCounted;
            }
            wBefore = wBefore.add(w.multiply(BigDecimal.valueOf(prior)));
            wPeriod = wPeriod.add(w.multiply(BigDecimal.valueOf(now)));
        }
        BigDecimal left = wTotal.subtract(wBefore.min(wTotal));
        return wPeriod.min(left).max(BigDecimal.ZERO);
    }

    /** BUDGET only when the order has lines and every one of them has a budget per carton. */
    static WeightBasis weightBasis(List<Line> lines) {
        return !lines.isEmpty() && lines.stream().allMatch(l -> l.perCartonBudget() != null)
                ? WeightBasis.BUDGET : WeightBasis.CARTONS;
    }

    private static Map<UUID, BigDecimal> weights(List<Line> lines, WeightBasis basis) {
        Map<UUID, BigDecimal> weights = new HashMap<>();
        if (basis == WeightBasis.BUDGET) {
            lines.forEach(l -> weights.put(l.orderLineId(), l.perCartonBudget()));
        }
        return weights;
    }

    /**
     * A carton's weight: its line's budget per carton under BUDGET, 1 under CARTONS. Under BUDGET a carton of a line
     * the order does not list weighs nothing - every line is listed, so this is a carton the order cannot account for.
     */
    private static BigDecimal weight(Map<UUID, BigDecimal> weights, WeightBasis basis, UUID orderLineId) {
        return basis == WeightBasis.BUDGET ? weights.getOrDefault(orderLineId, BigDecimal.ZERO) : BigDecimal.ONE;
    }

    static BigDecimal amount(BigDecimal value) {
        return value.setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
    }

    /** {@code HALF_UP_2(margin × 100 / base)}, null when the base is zero. */
    static BigDecimal percent(BigDecimal margin, BigDecimal base) {
        if (base.signum() == 0) {
            return null;
        }
        return margin.multiply(HUNDRED).divide(base, PERCENT_SCALE, RoundingMode.HALF_UP);
    }
}
