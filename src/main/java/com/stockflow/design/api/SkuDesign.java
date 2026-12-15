package com.stockflow.design.api;

import java.util.UUID;

/**
 * The design a customer's own SKU was made to, as a line of a quote, an order or a contract shows it beside the SKU.
 *
 * @param sku        the customer's SKU, as stored
 * @param designId   the design (draft) the SKU's approved snapshot froze
 * @param name       what the design is called; the SKU's own name when the design has none
 * @param previewUrl a short-lived link showing the design's preview image; null when it has none, or the store signs
 *                   no browser links
 * @param designSnapshotId the approved snapshot the SKU was issued for ({@code product.customer_skus}); the SKU is
 *                   made to it and the link never changes, so a line of the SKU is printed to it (flow audit L5)
 * @param print      what the snapshot is printed with - method, layout, confirmed colours and plates (design-3d-print
 *                   plan §5.2, task 3.1): descriptive only, the SKU is one snapshot and the snapshot never changes, so
 *                   no line stores a copy. Null only where a caller built the record without it
 */
public record SkuDesign(String sku, UUID designId, String name, String previewUrl, UUID designSnapshotId,
                        UUID projectId, String projectName, DesignPrint print) {

    /** Without the print facts. */
    public SkuDesign(String sku, UUID designId, String name, String previewUrl, UUID designSnapshotId,
                     UUID projectId, String projectName) {
        this(sku, designId, name, previewUrl, designSnapshotId, projectId, projectName, null);
    }

    /**
     * Without the project. {@code projectId} is the project the design is in now (flow audit 2026-12-03 §2): a quote's
     * lines are checked against it.
     */
    public SkuDesign(String sku, UUID designId, String name, String previewUrl, UUID designSnapshotId) {
        this(sku, designId, name, previewUrl, designSnapshotId, null, null);
    }

    /** Without the snapshot. */
    public SkuDesign(String sku, UUID designId, String name, String previewUrl) {
        this(sku, designId, name, previewUrl, null);
    }
}
