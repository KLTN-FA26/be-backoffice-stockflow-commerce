package com.stockflow.inventory.api;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The cartons of a production order's goods written off as damaged after they were received (kltn-docs 20 §4.8, 17
 * §4.13): what the order module reads to draw up a replacement production order and to check the cartons it names
 * (17 BR-31). Its own interface rather than more of {@link InventoryService}: a read of the adjustments' outcome, with
 * nothing to hold or move.
 */
public interface DamagedWriteOffs {

    /**
     * The posted {@code DAMAGED} write-offs of whole cartons of the lots production order {@code productionOrderId}
     * opened (one lot per SKU, numbered with its code), oldest first. A write-off still pending, rejected or withdrawn
     * is not one: nothing was written off.
     */
    List<DamagedWriteOff> ofProductionOrder(UUID productionOrderId);

    /**
     * Per SKU of {@code skus}, the cartons of any lot written off as {@code DAMAGED} at {@code warehouseCode} since
     * {@code since}, posted only; a SKU with none is left out. Of any lot, because an order holds a SKU, not a lot: the
     * hold a damaged carton leaves uncovered may be another order's than the one it was printed for.
     */
    Map<String, Integer> cartonsSince(Collection<String> skus, String warehouseCode, Instant since);

    /**
     * As {@link #cartonsSince}, the cartons written off for any other reason - above all a count that did not find them -
     * and not found again since: unlike a damaged one, such a carton may still turn up.
     */
    Map<String, Integer> lostSince(Collection<String> skus, String warehouseCode, Instant since);
}
