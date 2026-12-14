package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.DeliveryBatchRecords;
import com.stockflow.order.internal.domain.Producer;
import com.stockflow.order.internal.domain.ProducerPrintTerms;
import com.stockflow.order.internal.domain.ProductionOrder;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * The labels a production order shows beside the ids it holds of its own module's rows - the sales order's number and
 * the producer's name, and for its detail page (#526) how to reach the producer, the replacement links and when it was
 * accepted - read for a whole page at once, so a list names them without a lookup per row.
 */
public interface ProductionOrderReferences {

    /** The order number of each of {@code orderIds}, in one statement; an unknown id is absent. */
    Map<UUID, String> orderNumbers(Collection<UUID> orderIds);

    /** Each of {@code producerIds}, in one statement; an unknown id is absent. */
    Map<UUID, Producer.Contact> producers(Collection<UUID> producerIds);

    /**
     * What each of {@code producerIds} states for the print methods it declares, by method id, in one statement: only
     * the methods for which it states a minimum or a lead time; a producer stating none is absent.
     */
    Map<UUID, Map<UUID, ProducerPrintTerms>> producerPrintTerms(Collection<UUID> producerIds);

    /** The code of each of {@code productionOrderIds}, in one statement; an unknown id is absent. */
    Map<UUID, String> productionOrderCodes(Collection<UUID> productionOrderIds);

    /**
     * The live replacements (any but CANCELLED) of each of {@code productionOrderIds}, oldest first, in one statement;
     * one with none is absent.
     */
    Map<UUID, java.util.List<ProductionOrder.ReplacementRef>> replacementsOf(Collection<UUID> productionOrderIds);

    /** When each of {@code productionOrderIds} was last recorded ACCEPTED, in one statement; one never accepted is absent. */
    Map<UUID, java.time.Instant> acceptedAt(Collection<UUID> productionOrderIds);

    /**
     * The number and window in force (17 BR-28: its latest move, else the window signed) of each of {@code batchIds}, in
     * one statement; an unknown id is absent.
     */
    Map<UUID, DeliveryBatchRecords.BatchWindow> batchWindows(Collection<UUID> batchIds);
}
