package com.stockflow.inventory.internal.controller.dto;

import java.util.List;

/**
 * The trial packing of many bins at once - a warehouse's or a shelf's - for the warehouse 3D map (owner request
 * 2026-12-05). An object rather than a bare list so a field can be added without breaking a reader.
 *
 * @param bins each bin as {@link BinPackingResponse}, by location code
 */
public record BinPackingsResponse(List<BinPackingResponse> bins) {
}
