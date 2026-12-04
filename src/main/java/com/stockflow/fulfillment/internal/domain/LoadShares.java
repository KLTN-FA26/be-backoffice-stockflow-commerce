package com.stockflow.fulfillment.internal.domain;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * How one dispatched vehicle's price is shared out over the orders it carried (VC-15; HOP-DONG-API §1.12): by the
 * volume of each order's cartons over the volume of every carton on the vehicle, because the vehicle was chosen and
 * priced for the room the goods take. The share is of the whole load, whatever part of it a reader asks about: a
 * report narrowed to one customer still charges that customer only for its own room on the truck.
 *
 * <p><b>By count when a size is missing.</b> One carton without a size would make the volumes of the others too large
 * a part of the total, and nothing tells how much room it took; counting cartons for that load treats every carton
 * alike rather than pretending the unmeasured one was empty. A labelled carton always has its size
 * ({@code ck_package_labeled}), so this is for parcels recorded before sizes were required.</p>
 *
 * <p>Shares are unrounded ({@link MathContext#DECIMAL128}): the report multiplies them by the price and rounds once.</p>
 */
public final class LoadShares {

    private LoadShares() {
    }

    /**
     * The cartons of one order line on the load.
     *
     * @param orderLineId null for a parcel that names no pick line (packed before cartons were picked whole): it takes
     *                    room on the vehicle, so it counts in the shares, but belongs to no line
     * @param sized       how many of the {@code count} cartons have all three sizes
     * @param volume      the volume of those sized cartons (cm³)
     */
    public record Cartons(UUID orderId, UUID orderLineId, int count, int sized, BigDecimal volume) {

        public Cartons {
            Objects.requireNonNull(orderId, "orderId");
            if (count < 1 || sized < 0 || sized > count) {
                throw new IllegalArgumentException("count must be positive and sized within it");
            }
            volume = volume == null ? BigDecimal.ZERO : volume;
        }
    }

    /**
     * One order's part of the load.
     *
     * @param share              0..1, unrounded
     * @param byCount            the load was shared by carton count, a carton of it having no size
     * @param cartonsByOrderLine the order's cartons on the load by order line (parcels without a line left out)
     */
    public record Share(UUID orderId, BigDecimal share, boolean byCount, Map<UUID, Integer> cartonsByOrderLine) {
    }

    /** The share of each order on one load, in the order the orders first appear; empty for no cartons. */
    public static List<Share> of(Collection<Cartons> load) {
        if (load.isEmpty()) {
            return List.of();
        }
        boolean byCount = load.stream().anyMatch(c -> c.sized() < c.count());
        BigDecimal totalVolume = load.stream().map(Cartons::volume).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (totalVolume.signum() <= 0) {
            byCount = true;
        }
        long totalCount = load.stream().mapToLong(Cartons::count).sum();

        Map<UUID, BigDecimal> volumes = new LinkedHashMap<>();
        Map<UUID, Long> counts = new LinkedHashMap<>();
        Map<UUID, Map<UUID, Integer>> lines = new LinkedHashMap<>();
        for (Cartons c : load) {
            volumes.merge(c.orderId(), c.volume(), BigDecimal::add);
            counts.merge(c.orderId(), (long) c.count(), Long::sum);
            Map<UUID, Integer> byLine = lines.computeIfAbsent(c.orderId(), k -> new LinkedHashMap<>());
            if (c.orderLineId() != null) {
                byLine.merge(c.orderLineId(), c.count(), Integer::sum);
            }
        }
        List<Share> shares = new ArrayList<>(volumes.size());
        for (UUID order : volumes.keySet()) {
            BigDecimal share = byCount
                    ? BigDecimal.valueOf(counts.get(order)).divide(BigDecimal.valueOf(totalCount), MathContext.DECIMAL128)
                    : volumes.get(order).divide(totalVolume, MathContext.DECIMAL128);
            shares.add(new Share(order, share, byCount, Map.copyOf(lines.get(order))));
        }
        return shares;
    }
}
