package com.stockflow.customer.api;

import java.util.Set;
import java.util.UUID;

/**
 * A page of the customer list.
 *
 * @param salesOwnerId    customers whose stored owner (or the one who left them) is this account (sales-owner plan
 *                        BR-S11 "my customers", and "by salesperson"); null for all
 * @param salesOwnerState only customers in this state ({@code ASSIGNED}, {@code NEEDS_ASSIGNMENT}, {@code UNASSIGNED});
 *                        null for all
 * @param taxCodeMissing  true: only customers without a tax code (owner decision D41, the "tax code missing"
 *                        flag); null or false: all
 * @param customerIds     only these customers - a {@link SalesReach} set ("responsible to me", "covered by me", role
 *                        screens K-1); null for all. An empty set is a scope that names nobody and answers an empty
 *                        page without a query, never "no filter" (the {@code Specs.eq} trap)
 */
public record ListCustomersQuery(int page, int size, String search, String status, String sort, UUID segmentId,
                                 UUID salesOwnerId, SalesOwnerState salesOwnerState, Boolean taxCodeMissing,
                                 Set<UUID> customerIds) {

    public ListCustomersQuery {
        customerIds = customerIds == null ? null : Set.copyOf(customerIds);
    }

    /** No customer-set restriction. */
    public ListCustomersQuery(int page, int size, String search, String status, String sort, UUID segmentId,
                              UUID salesOwnerId, SalesOwnerState salesOwnerState, Boolean taxCodeMissing) {
        this(page, size, search, status, sort, segmentId, salesOwnerId, salesOwnerState, taxCodeMissing, null);
    }

    /** No owner or tax code filter. */
    public ListCustomersQuery(int page, int size, String search, String status, String sort, UUID segmentId) {
        this(page, size, search, status, sort, segmentId, null, null, null);
    }

    /** No group filter. */
    public ListCustomersQuery(int page, int size, String search, String status, String sort) {
        this(page, size, search, status, sort, null);
    }
}
