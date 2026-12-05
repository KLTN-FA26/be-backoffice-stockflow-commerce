package com.stockflow.product.api;

import java.util.UUID;

/**
 * Issue a customer's own SKU for an approved design.
 *
 * @param designSnapshotId the approved design snapshot the SKU is made to; one SKU per snapshot
 * @param customerId       the owner
 * @param sku              the code the Production Coordinator typed ({@link CustomerSkuCode}): the source variant's
 *                         SKU, a hyphen and more (kltn-docs 12 §4.5, chốt lại 2026-12-05)
 * @param sourceSku        the variant the design was drawn on
 * @param name             what the SKU is called, usually the design's name; the source variant's name when blank
 */
public record IssueCustomerSkuCommand(UUID designSnapshotId, UUID customerId, String sku, String sourceSku,
                                      String name) {
}
