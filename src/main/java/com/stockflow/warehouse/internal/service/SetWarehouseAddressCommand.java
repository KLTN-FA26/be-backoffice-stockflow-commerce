package com.stockflow.warehouse.internal.service;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * The one-time setting of the address of a warehouse registered before D146 with no point: its text and its point
 * ({@code geoSource} GOONG or PIN), together.
 *
 * @param expectedVersion the version the screen read; a different current version is a 409
 */
public record SetWarehouseAddressCommand(UUID warehouseId, String address, BigDecimal latitude, BigDecimal longitude,
                                         String geoSource, long expectedVersion) {
}
