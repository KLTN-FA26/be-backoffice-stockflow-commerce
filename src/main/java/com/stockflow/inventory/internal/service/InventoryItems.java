package com.stockflow.inventory.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.inventory.api.ItemLogistics;
import com.stockflow.inventory.spi.SkuNames;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * An inventory item addressed by its own id. The item is what stock and picking hang off, so it is read
 * and edited without going through a product or a variant: nothing here knows either exists. The version an edit
 * quotes back is the item's, and every method answers with the same {@link Detail} so a client never has to read
 * twice to see what it changed.
 *
 * <p>Logistics are the only group an edit replaces: the stock policy is fixed (lot-tracked, no serial numbers, first in
 * first out - kltn-docs 01 BR-17), so there is nothing to configure per item (team plan 5-5).</p>
 */
public interface InventoryItems {

    /**
     * The item: identity and logistics, and what the catalogue calls it and whose SKU it is (#571).
     *
     * @param names null when the catalogue knows no such SKU (or is not loaded)
     */
    record Detail(UUID id, String sku, long version, ItemLogistics logistics, SkuNames.ItemNames names) {}

    /**
     * One row of the item list: what a picker of items needs, without the dimensions of a detail.
     *
     * @param names what the catalogue calls the SKU; null when it knows no such SKU (or is not loaded)
     * @param stock null when the caller may not see stock
     */
    record Summary(UUID id, String sku, String unitOfMeasure, String barcode, SkuNames.ItemNames names,
                   Stock stock) {}

    /**
     * An item's stock in the warehouses the list was asked about (#555): the very figures of its levels
     * ({@code InventoryService.levelsOf}) summed over those warehouses, {@code atp} no more than is left system-wide.
     *
     * @param byStatus   units per stock status; a status with none is absent
     * @param warehouses the warehouses holding cartons of it, by code
     */
    record Stock(int onHand, int available, int reserved, int allocated, int atp,
                 int onHandCartons, int availableCartons, int atpCartons,
                 Map<String, Integer> byStatus, List<WarehouseStock> warehouses,
                 int lotCount, Instant oldestLotReceivedAt, Instant lastMovementAt, Instant lastOutboundAt) {}

    /** @param name null for a warehouse that is no longer active */
    record WarehouseStock(String code, String name, int onHand, int atp) {}

    /**
     * @param sku       exact match; {@code q} is a case-insensitive substring of the SKU or the barcode, with no
     *                  wildcard meaning for {@code %} and {@code _}; null filters are not applied
     * @param warehouse a warehouse prefix: every figure only there; null for every warehouse the caller may see
     * @param sort      {@code property,direction} over {@code InventoryItemSearch.SORTABLE}; null for SKU order
     * @param withStock whether to read the stock at all; the stock filters and a sort other than {@code sku} need it
     */
    record ItemQuery(String sku, String q, String warehouse, Boolean inStock, Boolean hasHeld, String sort,
                     int page, int size, boolean withStock) {}

    /** Items in SKU order, one page at a time. */
    PageResponse<Summary> search(ItemQuery query);

    /** @throws com.stockflow.common.error.BusinessException INVENTORY_ITEM_NOT_FOUND when no item has this id */
    Detail get(UUID id);

    /** Replaces the item's logistics when {@code expectedVersion} is still current. */
    Detail describe(UUID id, long expectedVersion, ItemLogistics logistics);
}
