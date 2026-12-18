package com.stockflow.order.internal.domain;

/** Where a {@link RouteChangeRequest} stands ({@code ck_route_change_request_status}). */
public enum RouteChangeStatus {
    /** Asked by the coordinator; the Accountant costs it. */
    REQUESTED,
    /** Costed with a cost risen; the Sales Manager decides it. */
    AWAITING_APPROVAL,
    /** The new route version and costs were written. Final. */
    APPLIED,
    /** The Sales Manager refused it. Final. */
    REJECTED,
    /** The coordinator withdrew it. Final. */
    WITHDRAWN;

    /** Whether it still waits ({@code uk_route_change_request_open}: one per pricing request). */
    public boolean open() {
        return this == REQUESTED || this == AWAITING_APPROVAL;
    }
}
