package com.stockflow.order.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A <b>deal</b> as another module names it (the chat's "chat by deal", option A of 2026-12-05): one chain of documents -
 * a quote, the order converted from it, that order's contract, its installments, its shipments, its invoices - read
 * straight from this module's tables, one statement per kind of fact, never an aggregate.
 *
 * <p><b>The deal's key</b> is the id of its <i>standard</i> quote: the quote the order is converted from, the one a
 * supplementary quote ({@code kind = SUPPLEMENT}) continues ({@code base_quote_id}). An order no standard quote was
 * converted to is a deal of its own, keyed by the order's id. The key never changes over the deal's life: a quote
 * converts to one order ({@code uk_quote_converted_order}), an order is converted from at most one standard quote, and
 * an order that exists is never the conversion of a quote drawn later - so "deal = order when there is one, else quote"
 * would have re-keyed every message tagged while the deal was only a quote, while this key does not move.</p>
 *
 * <p>What the customer may see of a deal follows their portal's own rules ({@link ProjectDossiers}): a quote once it
 * was sent and is not waiting for the Sales Manager's price review; an order once it is not a DRAFT; a contract once it
 * was sent.</p>
 */
public interface SalesDeals {

    /**
     * One deal.
     *
     * @param key                 the standard quote's id, or the order's for an order of no quote
     * @param projectId           the design project of its standard quote; null for a legacy quote or an order of no
     *                            quote (the customer's general conversation)
     * @param quoteId             its standard quote; null for an order of no quote
     * @param quoteStatus         the order module's name (DRAFT, PENDING_APPROVAL, SENT, ACCEPTED, CHANGES_REQUESTED,
     *                            EXPIRED, CANCELLED, CONVERTED)
     * @param quoteRevising       a quote that was sent and is a draft again while Sales revise it (the customer reads
     *                            it CHANGES_REQUESTED)
     * @param quoteSeenByCustomer the customer was sent it and it is not waiting for the price review
     * @param orderId             the order converted from it; null while there is none
     * @param createdAt           when the deal began: its quote's creation, or its order's
     */
    record Deal(UUID key, UUID customerId, UUID projectId, UUID quoteId, String quoteNumber, String quoteStatus,
                boolean quoteRevising, boolean quoteSeenByCustomer, UUID orderId, String orderNumber,
                String orderStatus, BigDecimal orderTotal, String currency, Instant createdAt) {

        /** Whether the customer may see its order: one that is not a DRAFT (17 §5.2). */
        public boolean orderSeenByCustomer() {
            return orderId != null && !"DRAFT".equals(orderStatus);
        }

        /** Whether the customer may see the deal at all: its quote or its order. */
        public boolean seenByCustomer() {
            return quoteSeenByCustomer || orderSeenByCustomer();
        }
    }

    /**
     * The deal of each document asked - a quote (standard or supplementary) or an order - by the id asked; an id that
     * is neither is not a key. A deal's key asked is its own deal. Two statements whatever the number of ids.
     */
    Map<UUID, Deal> ofDocuments(Collection<UUID> documentIds);

    /** The deals of {@code customerId}'s design project: one per standard quote of the project, the newest first. */
    List<Deal> ofProject(UUID customerId, UUID projectId);

    /** An order's contract now: its latest, a cancelled one only when there is no other. */
    record Contract(UUID id, String number, String status, Instant sentAt) {
    }

    /**
     * One shipment of the order, as far as the order is told ({@link OrderShipmentStatus}).
     *
     * @param deliveryBatchSeq the delivery batch it carries, by its place in the contract's schedule; null for none
     */
    record Shipment(UUID id, String code, String status, Integer deliveryBatchSeq, Instant handedOverAt,
                    Instant outcomeAt) {
    }

    /**
     * Where an order of a deal stands beyond its own row.
     *
     * @param contract        its contract; null while there is none (for the customer: none sent)
     * @param deliveryBatches how many delivery batches that contract's schedule has; 0 without one
     * @param shipments       its shipments, the first handed over first
     */
    record Progress(UUID orderId, Contract contract, int deliveryBatches, List<Shipment> shipments) {

        public Progress {
            shipments = shipments == null ? List.of() : List.copyOf(shipments);
        }
    }

    /**
     * {@link Progress} of each of {@code orderIds}, by order id; every id asked that is an order is a key. Three
     * statements whatever the number of orders.
     *
     * @param forCustomer leave out a contract the customer was not sent
     */
    Map<UUID, Progress> progress(Collection<UUID> orderIds, boolean forCustomer);
}
