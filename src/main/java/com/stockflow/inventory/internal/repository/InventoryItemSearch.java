package com.stockflow.inventory.internal.repository;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Read side for the inventory item list. Outside the domain port for the same reason as {@link StockBrowseSearch}:
 * paging is Spring Data's vocabulary, and the list needs only a few columns of a row that has thirty.
 */
public interface InventoryItemSearch {

    /** What the list may be sorted by (#555); every order ends on the SKU, which is unique. */
    List<String> SORTABLE = List.of("sku", "onHand", "available", "lastMovementAt", "oldestLotReceivedAt");

    /** @param stock null when the stock was not asked for: then neither read nor filtered by */
    record Row(UUID id, String sku, String unitOfMeasure, String barcode, Stock stock) {
    }

    /**
     * What the list reads of an item's stock in the warehouses asked for: the cartons in stock (whole cartons, units
     * of their counts) and the ledger lines that touch those warehouses.
     *
     * @param lotCount           lots of the cartons in stock
     * @param oldestReceivedAt   the FIFO date of the oldest carton in stock; null when none, or none has one
     * @param lastOutboundAt     the last carton picked out of stock (a PICK line): the only way stock leaves for a
     *                           customer since transfers and in-house production went (ADR-0010)
     */
    record Stock(int lotCount, Instant oldestReceivedAt, Instant lastMovementAt, Instant lastOutboundAt) {
    }

    /**
     * @param sku   exact match
     * @param q     substring of the SKU or the barcode, case-insensitive; {@code %} and {@code _} match themselves
     * @param stock null to read no stock at all
     */
    record Criteria(String sku, String q, StockCriteria stock) {
    }

    /**
     * @param warehousePrefixes the warehouses whose stock counts; null for every warehouse, empty for none (a limited
     *                          caller assigned to no warehouse)
     * @param inStock           true for items with cartons in stock there, false for those with none, null for both
     * @param hasHeld           true for items with a carton there that may not be sold (QUARANTINE, BLOCKED, DAMAGED),
     *                          false for those with none, null for both
     */
    record StockCriteria(Collection<String> warehousePrefixes, Boolean inStock, Boolean hasHeld) {
    }

    /** Ordered by {@code pageable}'s sort over {@link #SORTABLE}, then by SKU, so a page boundary never moves. */
    Page<Row> items(Criteria criteria, Pageable pageable);

    /**
     * Units in stock of each of {@code skus} per stock status, in the warehouses of {@code warehousePrefixes} (null
     * for all): the item list's {@code byStatus}, one query for the page. A SKU or a status with none is absent.
     */
    Map<String, Map<String, Integer>> unitsByStatus(Collection<String> skus, Collection<String> warehousePrefixes);

    /**
     * The SKUs whose item carries exactly this barcode, in either case: one at most, as barcodes are unique
     * ({@code uk_inventory_items_barcode}), but a list so that a case-only twin is not hidden.
     */
    List<String> skusWithBarcode(String barcode);
}
