package com.stockflow.inventory.internal.repository;

import com.stockflow.inventory.internal.domain.LotTrace;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Read side of the lot trace (SCRUM-153): plain SQL over {@code stock_lot}, {@code stock_package},
 * {@code stock_reservation} and {@code stock_movement}, all in this module's schema.
 *
 * <p>{@code warehouses} are warehouse prefixes — the first part of every location code — and narrow every figure
 * to locations inside them; empty means every warehouse. A lot "was in" a warehouse when a stock row of it sits
 * there or a ledger line of it names a location there.</p>
 */
public interface LotTraceSearch {

    /**
     * @param from    inclusive; with {@code to}, a lot must have a ledger line in this window (inside {@code warehouses})
     * @param to      exclusive
     * @param orderId a lot must have an allocation of this order on one of its cartons, or a ledger line naming it,
     *                inside {@code warehouses}; null for any order
     */
    record Filter(String sku, String lotNumber, Set<String> warehouses, Instant from, Instant to, UUID orderId) {
        public Filter {
            warehouses = warehouses == null ? Set.of() : Set.copyOf(warehouses);
        }

        /** Without an order. */
        public Filter(String sku, String lotNumber, Set<String> warehouses, Instant from, Instant to) {
            this(sku, lotNumber, warehouses, from, to, null);
        }
    }

    long countLots(Filter filter);

    List<LotTrace.Summary> lots(Filter filter, long offset, int limit);

    /** The lot, when it exists and — with {@code warehouses} — was in one of them. */
    Optional<LotTrace.Summary> lot(UUID lotId, Set<String> warehouses);

    List<LotTrace.Balance> balances(UUID lotId, Set<String> warehouses);

    List<LotTrace.Hold> holds(UUID lotId, Set<String> warehouses);

    List<LotTrace.OrderLeg> orders(UUID lotId, Set<String> warehouses);

    /** @param hideCountedSlots leave out the lines of slots a cycle count holds (SCRUM-146) */
    long countMovements(UUID lotId, Set<String> warehouses, Instant from, Instant to, boolean hideCountedSlots);

    List<LotTrace.Movement> movements(UUID lotId, Set<String> warehouses, Instant from, Instant to, long offset,
                                      int limit, boolean hideCountedSlots);
}
