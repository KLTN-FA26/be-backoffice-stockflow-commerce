package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by <b>product</b> when a customer's own SKU stops being sold - BLOCKED or OBSOLETE (SOAT-THIET-KE #9;
 * KE-HOACH 3.11.6). Delivered after commit. {@code order} retires the plate sets only that SKU printed with once it is
 * OBSOLETE (a shared set stays for the SKUs still sold).
 *
 * @param status {@code BLOCKED} or {@code OBSOLETE}
 */
public record CustomerSkuStatusChanged(UUID customerSkuId, String sku, UUID customerId, String status, Instant at) {
}
