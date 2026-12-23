package com.stockflow.order.internal.domain;

import java.util.Optional;
import java.util.UUID;

/** The warehouse an order is released from: does it exist, and its code for {@code OrderReleased}. */
public interface WarehouseDirectory {

    Optional<String> codeOf(UUID warehouseId);

    /** The warehouse of this id, active or not: its code and name, for a screen that says where an order ships from. */
    Optional<Warehouse> find(UUID warehouseId);

    /** Each of {@code warehouseIds}, active or not, in one read; an unknown id is absent. */
    java.util.Map<UUID, Warehouse> findAll(java.util.Collection<UUID> warehouseIds);

    /** 4B-7: the warehouses an order may ship from - every ACTIVE one, by code. */
    java.util.List<Warehouse> active();

    /**
     * The STAGING area of {@code warehouseId} a release sends its cartons to: {@code requested}, or the warehouse's only
     * active one when none is named (decided 2026-12-04, kltn-docs 07 §4.1).
     *
     * @throws com.stockflow.common.error.BusinessException 422 {@code STAGING_AREA_INVALID}
     */
    String stagingArea(UUID warehouseId, String requested);

    /** A warehouse as an order sees it. */
    record Warehouse(UUID id, String code, String name) {
    }
}
