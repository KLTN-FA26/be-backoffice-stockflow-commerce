package com.stockflow.procurement.internal.domain;

import java.time.LocalDate;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Port for the {@link GoodsReceipt} aggregate; the adapter maps {@code procurement.goods_receipts}. */
public interface GoodsReceiptRepository {

    Optional<GoodsReceipt> findById(UUID receiptId);

    /**
     * The receipt under a row lock ({@code SELECT ... FOR UPDATE}), read after the lock is taken so a caller that waited
     * sees the status and lines the holder committed. Deciding whether a receipt is fully put away from anything older
     * misses a decision made while it waited.
     */
    Optional<GoodsReceipt> findByIdForUpdate(UUID receiptId);
    GoodsReceipt save(GoodsReceipt receipt);

    /** {@code GR-yyyyMMdd-nnnn}, numbered per business day. */
    String nextNumber(LocalDate day);

    /**
     * 4A-5, kltn-docs 03 BR-02: units of these production order lines counted on receipts that are not cancelled -
     * drafts included, posted ones too - per line, {@code excludingReceiptIds} (never empty) left out.
     */
    Map<UUID, Integer> unitsOnProductionReceipts(Collection<UUID> productionOrderLineIds, Set<UUID> excludingReceiptIds);
}
