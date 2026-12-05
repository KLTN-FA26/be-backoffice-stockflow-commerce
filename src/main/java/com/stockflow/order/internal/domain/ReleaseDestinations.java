package com.stockflow.order.internal.domain;

import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * Where the cartons of an order's last release go (decided 2026-12-04, kltn-docs 07 §4.1): the warehouse's dispatch
 * area, or one of its STAGING areas. The release chooses its cartons nearest that place, and the pick task opened
 * afterwards takes it as its default destination. A hint kept beside the order, not a rule of it: no row means the
 * dispatch area, as before the choice existed.
 */
public interface ReleaseDestinations {

    /**
     * The last release's choice, replacing any earlier one.
     *
     * @param stagingLocationCode the STAGING area; null: the dispatch area
     */
    void record(UUID orderId, String stagingLocationCode, UUID chosenBy, Instant chosenAt);

    /** The STAGING area of each order among {@code orderIds} whose last release chose one; the others are absent. */
    Map<UUID, String> stagingAreasOf(Collection<UUID> orderIds);
}
