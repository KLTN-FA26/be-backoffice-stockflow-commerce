package com.stockflow.order.internal.domain;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The print sample rounds of production orders (4A-4), and their photos and videos. Written under the production order's
 * lock, which every caller takes first (its sales order before it): the rounds have no version of their own.
 */
public interface SampleRoundRepository {

    /** The rounds of one production order, as {@link SampleRounds}. */
    SampleRounds of(UUID productionOrderId);

    /** The rounds of several production orders, each production order's in round order; none for one without. */
    Map<UUID, SampleRounds> of(Collection<UUID> productionOrderIds);

    /** The production order a round belongs to. */
    Optional<UUID> productionOrderOf(UUID roundId);

    /** The customer's production orders whose print sample waits for them (13 §4.3 step 5), oldest round first. */
    List<UUID> awaitingCustomer(UUID customerId);

    /**
     * The customer's production orders that have print sample rounds, those with a round waiting first, then the
     * latest round opened first (the storefront's print-sample page, 13 §4.3 step 5).
     */
    IdPage ofCustomer(UUID customerId, int page, int size);

    /** One page of ids and how many there are in all. */
    record IdPage(List<UUID> ids, long total) {
    }

    /**
     * The production orders needing print sample work from the coordinator (D137), the one touched last first (SORT-COL-0303): those
     * ACCEPTED with no round yet ({@code NEEDS_ROUND}), those whose latest round waits for the customer
     * ({@code AWAITING_CUSTOMER}), those whose latest round came back with SKUs to print again
     * ({@code REPRINT_REQUESTED}). Every filter is optional; {@code warehouseIds} null is every warehouse.
     */
    IdPage queue(String state, UUID producerId, UUID customerId, Collection<UUID> warehouseIds, int page, int size);

    /** A round just opened, with its SKUs and its photos and videos. */
    void insert(SampleRound round);

    /** A round answered - its SKUs' answers with it - or its physical sample recorded. */
    void update(SampleRound round);

    /**
     * A round waiting for the customer longer than the reminder allows, claimed for today's reminder. Only a round the
     * customer can answer something of - a SKU still waiting with a photo or video (audit P4).
     *
     * @param reminders how many times the customer has been reminded of it, today's included (audit P4: from the third,
     *                  whoever looks after the customer is told)
     */
    record ReminderDue(UUID roundId, UUID productionOrderId, String productionOrderCode, UUID customerId, int roundNo,
                       java.time.Instant openedAt, int reminders) {

        public ReminderDue {
            if (reminders < 1) {
                throw new IllegalArgumentException("A round claimed for a reminder has been reminded at least once");
            }
        }
    }

    /**
     * Claims for {@code today}'s reminder at most {@code limit} rounds still waiting for the customer of a production
     * order SAMPLE_PENDING, opened before {@code openedBefore}, not reminded yet today: each is marked reminded today
     * by the same statement, so a second run - or a second instance - the same day claims none of them again.
     */
    List<ReminderDue> claimReminders(java.time.Instant openedBefore, java.time.LocalDate today, int limit);

    /** Photos or videos added to a round already stored. */
    void addMedia(UUID roundId, List<SampleRound.Media> media);

    /**
     * Of {@code storageKeys}, those a round already shows, with the round - an upload attached by an earlier try of the
     * same request, or one attached elsewhere.
     */
    Map<String, UUID> roundsOfKeys(Collection<String> storageKeys);
}
