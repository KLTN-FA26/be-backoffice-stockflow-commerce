package com.stockflow.order.internal.service;

import java.util.UUID;

/**
 * The carrier report's system user (V20270207000500): who {@code order_hold.resolved_by} names when the system lifts
 * a DELIVERY_FAILED hold because the carrier's own later report undid the failure - a webhook, which names no user.
 * DISABLED, with no password and no role: it signs in nowhere.
 */
final class CarrierReportUser {

    static final UUID ID = UUID.fromString("0193c000-0000-7000-8000-00000000ca01");

    private CarrierReportUser() {
    }
}
