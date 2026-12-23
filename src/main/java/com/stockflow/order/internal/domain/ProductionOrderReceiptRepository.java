package com.stockflow.order.internal.domain;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence port of the goods receipts each production order has open (4A-5, {@code ordering.production_order_receipt},
 * kltn-docs 03 edge cases). A receipt is registered as a draft when it is started and settled once: confirmed when its
 * cartons are counted in, cancelled when the draft is. The database refuses a registration that drifts from its
 * receipt ({@code tg_goods_receipts_production_registered}).
 */
public interface ProductionOrderReceiptRepository {

    /** Where a registered receipt stands. */
    enum Status { DRAFT, CONFIRMED, CANCELLED }

    /** One receipt of a production order. */
    record Registered(UUID productionOrderId, UUID receiptId, String receiptNumber, Status status) {
    }

    /** A draft receipt that says what was handed over: cartons by production order line. */
    record OpenHandover(UUID productionOrderId, UUID receiptId, String receiptNumber, Instant openedAt,
                        Map<UUID, Integer> cartonsByLine) {
    }

    Optional<Registered> find(UUID productionOrderId, UUID receiptId);

    /** Registers a draft receipt of the production order. */
    void open(UUID productionOrderId, UUID receiptId, String receiptNumber, Instant at);

    /** Writes, once, the cartons of each production order line handed over with a registered draft. */
    void handOver(UUID receiptId, Map<UUID, Integer> cartonsByLine);

    /** The handovers of these production orders the warehouse has not settled, by receipt number. */
    List<OpenHandover> openHandovers(Collection<UUID> productionOrderIds);

    /** What was handed over with a receipt, by production order line; empty for one started without a handover. */
    Map<UUID, Integer> handedOver(UUID receiptId);

    /** The cartons handed over with each of these receipts, all lines together; one without a handover is left out. */
    Map<UUID, Integer> cartonsHandedOver(Collection<UUID> receiptIds);

    /** Settles a draft: {@code CONFIRMED} or {@code CANCELLED}. */
    void settle(UUID productionOrderId, UUID receiptId, Status status, Instant at);

    /** The numbers of the production order's draft receipts, in order; empty when none is open. */
    List<String> drafts(UUID productionOrderId);
}
