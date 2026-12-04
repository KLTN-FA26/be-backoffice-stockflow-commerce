package com.stockflow.inventory.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/**
 * An inventory item as the back office edits it: its logistics. There are no stock thresholds and no expiry settings
 * (the module raises no stock alert and tracks no expiry, kltn-docs 20 BR-13, 01 BR-17), and no stock policy: every SKU
 * is lot-tracked, without serial numbers, first in first out (01 BR-17, team plan 5-5). There is no weight or size
 * either: those are the carton's, and the carton is the catalogue variant's (01 BR-03, V20261215000100, owner decision
 * Q1).
 *
 * <p>What the SKU is and whose it is (#571) are labels of the item, read with {@code inventory-inventory-items:READ}
 * alone: every item is a customer's SKU, so its owner is how a warehouse tells two alike apart.</p>
 */
@Schema(name = "InventoryItem")
public record InventoryItemResponse(
        UUID id,
        String sku,
        long version,
        Logistics logistics,
        @Schema(description = "The product the SKU is of; null when the catalogue knows no such SKU", nullable = true)
        UUID productId,
        @Schema(nullable = true)
        String productName,
        @Schema(description = "The customer's SKU name, or the catalogue variant's", nullable = true)
        String variantName,
        @Schema(description = "The customer's SKU (product.customer_skus); null for a catalogue variant's code",
                nullable = true)
        UUID customerSkuId,
        @Schema(description = "The customer owning the SKU; null when no customer does", nullable = true)
        UUID ownerCustomerId,
        @Schema(nullable = true)
        String ownerCustomerName,
        @Schema(description = "Tax code, or KH and eight characters of the id", nullable = true)
        String ownerCustomerCode) {

    /**
     * Whether a carton may be turned is no longer here: it is the catalogue variant's ({@code rotatable} on the
     * variant, owner decision Q9, V20270104000200), like the carton itself.
     */
    public record Logistics(String unitOfMeasure, String barcode) {
    }

}
