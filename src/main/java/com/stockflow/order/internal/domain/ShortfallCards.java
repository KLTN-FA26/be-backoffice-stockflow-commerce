package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The shortfall cards and the reductions that carry them out (P7b; P1a D2, D3) - a port, written under the order's
 * row lock. The tables' triggers check the lifecycle again.
 */
public interface ShortfallCards {

    /**
     * A reduction: cartons taken off the order (17 §4.16 step 74). Final since GT-43 (14/12/2026): {@code revertedAt}
     * and its companions are read only for a reduction reversed before (TT-9 as it was); nothing reverts one now.
     */
    record Reduction(UUID id, UUID orderId, String source, UUID sourceId, UUID executedBy, Instant executedAt,
                     Instant revertedAt, UUID revertedBy, String revertReason, List<ReductionLine> lines) {
        public Reduction {
            lines = lines == null ? List.of() : List.copyOf(lines);
        }

        public boolean inForce() {
            return revertedAt == null;
        }

        public BigDecimal amount() {
            return lines.stream().map(ReductionLine::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        }
    }

    /** One order line's cartons reduced, at the line's unit price with VAT, the amount rounded to the dong. */
    record ReductionLine(UUID orderLineId, UUID deliveryBatchId, int cartons, BigDecimal unitPriceGross,
                         BigDecimal amount) {
    }

    /** Inserts a new card, or writes the moves of one read before (its version checked). */
    ShortfallCard save(ShortfallCard card);

    Optional<ShortfallCard> find(UUID cardId);

    /** The order's cards, oldest first. */
    List<ShortfallCard> ofOrder(UUID orderId);

    /** The shipment's live card - SENT or ANSWERED - if any. */
    Optional<ShortfallCard> liveOfShipment(UUID shipmentId);

    /** The shipment's cards carried out by a reduction still in force. */
    List<ShortfallCard> reducedOfShipment(UUID shipmentId);

    /** Cards in {@code status} (any when null) of the customers given (all when null), changed last first. */
    List<ShortfallCard> list(ShortfallCard.Status status, Collection<UUID> customers, int limit);

    /** SENT cards whose day to choose passed before {@code today}, oldest due first. */
    List<ShortfallCard> sentDueBefore(LocalDate today, int limit);

    /** The next card number of the order: {@code <order number>-GT<n>}. */
    String nextCode(UUID orderId, String orderNumber);

    void saveReduction(Reduction reduction);

    Optional<Reduction> findReduction(UUID reductionId);

    // ---- P7c: make-up deliveries ---------------------------------------------------------------------------------

    /**
     * A hold taken for a make-up: a SKU reservation, or after the release one of the allocations that replaced it.
     *
     * @param cartonRemoved its picked carton was removed from the make-up, which lacks it again
     */
    record Hold(UUID cardId, UUID orderLineId, UUID reservationId, boolean cartonRemoved) {
    }

    /** The order's cards carried out as a make-up (released or not, handed over or not), oldest carried out first. */
    List<ShortfallCard> makeUpsOf(UUID orderId);

    /** The orders with a make-up carried out and not handed over, of any of {@code skus} (any SKU when null). */
    List<UUID> ordersWantingMakeUpHeld(Collection<String> skus);

    List<Hold> holdsOf(UUID cardId);

    /** The holds of the order's make-ups, every card at once. */
    List<Hold> makeUpHoldsOfOrder(UUID orderId);

    void recordHolds(UUID cardId, UUID orderLineId, Collection<UUID> reservationIds);

    /** The holds that replaced {@code replaced} (its allocations at release, or a reallocation) stand for its card. */
    void carry(UUID replaced, Collection<UUID> replacements);

    /** The picked carton of {@code reservationId} was removed from its make-up; idempotent, false for no make-up's hold. */
    boolean cartonRemoved(UUID reservationId);
}
