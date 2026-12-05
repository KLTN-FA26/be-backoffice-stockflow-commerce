package com.stockflow.warehouse.internal.service;

import com.stockflow.warehouse.internal.domain.MapUnit;

import java.math.BigDecimal;

/**
 * A new warehouse and its map frame. {@code prefix} is upper-cased and then never changes; so does the address, whose
 * point ({@code latitude}, {@code longitude}, {@code geoSource}: GOONG or PIN) is required (D146).
 */
public record RegisterWarehouseCommand(String prefix, String name, String address, BigDecimal latitude,
                                       BigDecimal longitude, String geoSource, String returnAddress,
                                       MapUnit mapUnit, BigDecimal mapWidth, BigDecimal mapHeight) {
}
