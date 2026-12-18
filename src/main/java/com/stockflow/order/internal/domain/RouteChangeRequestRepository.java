package com.stockflow.order.internal.domain;

import java.util.Optional;
import java.util.UUID;

/**
 * Persistence port of the route change requests (quote rework 18/12). A write locks the pricing request first, then the
 * change ({@link #findForUpdate}).
 */
public interface RouteChangeRequestRepository {

    Optional<RouteChangeRequest> findById(UUID id);

    /** The change under {@code FOR UPDATE}, refreshed. */
    Optional<RouteChangeRequest> findForUpdate(UUID id);

    /** Whether the pricing request has a change REQUESTED or AWAITING_APPROVAL. */
    boolean openExists(UUID pricingRequestId);

    /**
     * Writes a new change with its lines, or the changes of one read before: the version it was read at must still be
     * the stored one.
     *
     * @throws com.stockflow.common.error.BusinessException {@code OPTIMISTIC_LOCK} when it changed meanwhile
     */
    RouteChangeRequest save(RouteChangeRequest change);
}
