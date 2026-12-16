package com.stockflow.contracts;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Published by <b>order</b> when a customer SKU has a new cost sheet in force (ADR-0021; KE-HOACH 3.2, 3.9): the
 * Accountant entered or extended one, or a revision's sheet was copied from its parent SKU. The quotes waiting for that
 * cost can be priced now; the Sales users who asked for it are told.
 *
 * <p>Facts only, and no cost: a listener that needs the figures reads the sheet through the order module, under its
 * own permission. Published inside the transaction that saves the sheet, delivered after commit.</p>
 *
 * @param origin              {@code ENTERED}, {@code EXTENDED} or {@code COPIED_FROM_PARENT}
 * @param sourceSku           the SKU whose sheet this one was copied from (a revision's parent); null otherwise
 * @param fulfilledRequestIds the pricing requests this sheet answered (empty until the requests exist, B2.2)
 * @param previousOverride    whether the sheet this one replaced carried a SKU band of its own - the Sales Manager is
 *                            told to look at the band again, since a band never carries over by itself
 * @param enteredBy           who entered it; null for a copy nobody typed
 * @param stillMissingCartons the carton counts the SKU's open pricing request still waits for after this sheet - it
 *                            prices some and leaves these out; empty when nothing of the SKU waits. Sales are told
 *                            "a price is in, some counts still wait", never that the quote can be sent
 *                            (SOAT-CODE-3 #7). Counts only: no cost.
 */
public record CostSheetPublished(UUID costSheetId, String sku, UUID customerId, LocalDate validUntil, String origin,
                                 String sourceSku, List<UUID> fulfilledRequestIds, boolean previousOverride,
                                 UUID enteredBy, Instant at, List<Integer> stillMissingCartons) {

    public CostSheetPublished {
        fulfilledRequestIds = fulfilledRequestIds == null ? List.of() : List.copyOf(fulfilledRequestIds);
        stillMissingCartons = stillMissingCartons == null ? List.of() : List.copyOf(stillMissingCartons);
    }

    /** A sheet after which nothing of its SKU waits for a cost. */
    public CostSheetPublished(UUID costSheetId, String sku, UUID customerId, LocalDate validUntil, String origin,
                              String sourceSku, List<UUID> fulfilledRequestIds, boolean previousOverride,
                              UUID enteredBy, Instant at) {
        this(costSheetId, sku, customerId, validUntil, origin, sourceSku, fulfilledRequestIds, previousOverride,
                enteredBy, at, List.of());
    }
}
