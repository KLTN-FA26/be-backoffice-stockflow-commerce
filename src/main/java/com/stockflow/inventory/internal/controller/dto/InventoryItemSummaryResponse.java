package com.stockflow.inventory.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * One row of the inventory item list. No tracking mode: every SKU is lot-tracked (kltn-docs 01 BR-17).
 *
 * <p>The first four fields are the list's from before #555 and keep their names and types. The stock figures are
 * the SKU's levels ({@link StockLevelResponse}) summed over the warehouses shown, in units of {@code unitOfMeasure}
 * and again in whole cartons; all of them are null for a caller who may not read stock.</p>
 */
@Schema(name = "InventoryItemSummary")
public record InventoryItemSummaryResponse(
        UUID id,
        String sku,
        String unitOfMeasure,
        String barcode,

        @Schema(description = "The product the SKU is of; null when the catalogue knows no such SKU", nullable = true)
        UUID productId,
        @Schema(nullable = true)
        String productName,
        @Schema(description = "The customer's SKU name, or the catalogue variant's", nullable = true)
        String variantName,
        @Schema(description = "The SKU's status in the catalogue (customer's SKU or variant)", nullable = true,
                example = "ACTIVE")
        String variantStatus,
        @Schema(description = "The customer's SKU (product.customer_skus); null for a catalogue variant's code",
                nullable = true)
        UUID customerSkuId,
        @Schema(description = "The customer owning the SKU; null when no customer does", nullable = true)
        UUID ownerCustomerId,
        @Schema(nullable = true)
        String ownerCustomerName,
        @Schema(description = "Tax code, or KH and eight characters of the id", nullable = true)
        String ownerCustomerCode,

        @Schema(description = "Every unit in stock, whatever its status", nullable = true)
        Integer onHand,
        @Schema(description = "Units in AVAILABLE status, before holds", nullable = true)
        Integer available,
        @Schema(description = "Units held and not allocated", nullable = true)
        Integer reserved,
        @Schema(description = "Units allocated for picking", nullable = true)
        Integer allocated,
        @Schema(description = "Available to promise, never more than is left system-wide", nullable = true)
        Integer atp,
        @Schema(nullable = true)
        Integer onHandCartons,
        @Schema(nullable = true)
        Integer availableCartons,
        @Schema(nullable = true)
        Integer atpCartons,
        @Schema(description = "Units per stock status; only statuses with stock", nullable = true,
                example = "{\"AVAILABLE\": 100, \"QUARANTINE\": 12}")
        Map<String, Integer> byStatus,
        @Schema(description = "Warehouses holding stock of it, by code", nullable = true)
        List<Warehouse> warehouses,

        @Schema(description = "Lots of the cartons in stock", nullable = true)
        Integer lotCount,
        @Schema(description = "FIFO receipt date of the oldest carton in stock", nullable = true)
        Instant oldestLotReceivedAt,
        @Schema(description = "Latest ledger line touching the warehouses shown", nullable = true)
        Instant lastMovementAt,
        @Schema(description = "Latest carton picked out of stock", nullable = true)
        Instant lastOutboundAt
) {

    /** @param code the warehouse prefix; {@code name} null for a warehouse no longer active */
    @Schema(name = "InventoryItemWarehouse")
    public record Warehouse(String code, String name, int onHand, int atp) {
    }
}
