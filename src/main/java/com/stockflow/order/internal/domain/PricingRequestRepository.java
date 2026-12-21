package com.stockflow.order.internal.domain;

import java.util.Optional;
import java.util.UUID;

/**
 * Persistence port of the pricing requests (quote rework 18/12). Every write of a request reads it {@link #findForUpdate}
 * first ({@code ordering.pricing_request} {@code FOR UPDATE}), then what it writes after it (THIET-KE-BE §3).
 */
public interface PricingRequestRepository {

    Optional<PricingRequest> findById(UUID id);

    /**
     * The requests {@code ids} with their lines and routes, in three statements whatever their number, in the order of
     * {@code ids}; an id of no request is skipped.
     */
    java.util.List<PricingRequest> findAllById(java.util.Collection<UUID> ids);

    /** The request under {@code FOR UPDATE}, refreshed. */
    Optional<PricingRequest> findForUpdate(UUID id);

    /** Draws the running part of a new request's number ({@code ordering.pricing_request_number_seq}). */
    long nextNumberSequence();

    /**
     * Writes a new request with its lines, or the changes of one read before - its status, its moments and the route
     * versions added since it was read: the version it was read at must still be the stored one.
     *
     * @throws com.stockflow.common.error.BusinessException {@code OPTIMISTIC_LOCK} when it changed meanwhile
     */
    PricingRequest save(PricingRequest request);
}
