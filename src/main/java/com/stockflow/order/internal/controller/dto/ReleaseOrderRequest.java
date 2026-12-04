package com.stockflow.order.internal.controller.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/**
 * The warehouse the order is shipped from (SCRUM-423). How it travels is not chosen: every order ships as a full
 * truckload (kltn-docs 09 BR-08).
 *
 * @param deliveryBatchId     4B-8 (kltn-docs 17 BR-29): the delivery batch the caller means to release - it must be the
 *                            order's next one; null: the next one, whichever it is
 * @param destination         where the cartons go (decided 2026-12-04): {@code DISPATCH} or {@code STAGING}; null:
 *                            DISPATCH. The cartons are chosen nearest it, and the pick task takes it as its default
 * @param stagingLocationCode the STAGING area for {@code STAGING}; null: the warehouse's only active one
 */
public record ReleaseOrderRequest(@NotNull UUID warehouseId, UUID deliveryBatchId,
                                  @Pattern(regexp = "DISPATCH|STAGING") String destination,
                                  @Size(max = 64) String stagingLocationCode) {

    /** Without a batch: the next one. */
    public ReleaseOrderRequest(UUID warehouseId) {
        this(warehouseId, null);
    }

    /** To the dispatch area. */
    public ReleaseOrderRequest(UUID warehouseId, UUID deliveryBatchId) {
        this(warehouseId, deliveryBatchId, null, null);
    }

    /** Whether the cartons go to a STAGING area. */
    public boolean toStaging() {
        return "STAGING".equals(destination);
    }
}
