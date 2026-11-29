package com.stockflow.fulfillment.internal.controller.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * An order's load estimate at its shipping warehouse (role screens W-5): {@code current} is the CURRENT estimate of that
 * warehouse, or absent; {@code stale} names the estimate a change of shipping warehouse left behind - only when there is
 * no current one and the order's newest estimate is of another warehouse - so the screen can say "the estimate of
 * warehouse X is no longer valid, estimate again". It carries labels only, never the old estimate's figures.
 */
public record LoadEstimateOrderState(UUID orderId, UUID shippingWarehouseId, LoadEstimateResponse current,
                                     StaleEstimate stale) {

    /** @param warehouseCode the old warehouse's prefix, the code its locations and documents start with */
    public record StaleEstimate(UUID estimateId, UUID warehouseId, String warehouseCode, String warehouseName,
                                Instant createdAt, String createdBy) { }
}
