package com.stockflow.order.internal.domain;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * One customer SKU of a {@link PricingRequest}: its cartons and their split over the request's delivery batches,
 * frozen with the request ({@code ordering.pricing_request_line}, {@code tg_pricing_request_line_append_only}).
 *
 * @param designSnapshotId  the SKU's approved design snapshot: the method its warehouse must print
 * @param designId          the design a customer asked a price for (QUOTE_REQUEST, MERGE); null otherwise
 * @param batchCartons      the cartons in each delivery batch, one figure per batch, adding up to {@code cartons}
 * @param amendsOrderLineId SUPPLEMENT: the base order's line this line changes; null for a line it adds
 */
public record PricingRequestLine(UUID id, int lineNo, UUID customerSkuId, String sku, UUID designSnapshotId,
                                 UUID designId, UUID uomConversionId, int unitsPerCarton, int cartons,
                                 List<Integer> batchCartons, UUID amendsOrderLineId) {

    public PricingRequestLine {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(customerSkuId, "customerSkuId");
        Objects.requireNonNull(sku, "sku");
        Objects.requireNonNull(designSnapshotId, "designSnapshotId");
        Objects.requireNonNull(uomConversionId, "uomConversionId");
        batchCartons = List.copyOf(Objects.requireNonNull(batchCartons, "batchCartons"));
        if (lineNo < 1) {
            throw new IllegalArgumentException("a line is numbered from 1");
        }
    }

    /** {@code sku|cartons|b1,b2,...}: what of the line prices it ({@link PricingFingerprint}). */
    String fingerprintPart() {
        return sku + "|" + cartons + "|" + String.join(",", batchCartons.stream().map(String::valueOf).toList());
    }
}
