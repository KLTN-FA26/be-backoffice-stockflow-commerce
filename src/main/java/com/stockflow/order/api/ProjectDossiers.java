package com.stockflow.order.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * A design project's sales documents as another module lists them (design §7.4, the project dossier the chat shows
 * beside a project's conversation): its quotes - supplements too - and the orders placed from them, each order with its
 * contract and the supplements that amended it. Read straight from the order module's tables, one statement per kind,
 * never a document's aggregate.
 *
 * <p>For the customer ({@code forCustomer}) the rules of their portal hold: a quote Sales never sent is not there (a
 * draft, one waiting for the Sales Manager's price review), a quote sent and being revised reads as the customer last
 * saw it ({@code CHANGES_REQUESTED} or {@code revising}); an order is there once its contract is sent (a DRAFT order is
 * the staff's working paper, 17 §5.2), and a contract once it is sent.</p>
 */
public interface ProjectDossiers {

    /**
     * One quote of the project.
     *
     * @param kind                 STANDARD or SUPPLEMENT
     * @param baseNumber           a supplement's base quote's number; null for a standard quote
     * @param status               the order module's status, as the reader's side names it
     * @param revising             a quote that was sent and is a draft again while Sales revise it (flow audit §5.3)
     * @param deliveryAddressLabel where the goods go, as the quote's address snapshot reads; null for none
     * @param requestKey           what finds the quote that answered a design request (audit round 2 C4): for one drawn
     *                             from a pricing request, the design request it was confirmed from; for one drawn
     *                             before 18/12, the request id the old direct path derived from it
     * @param revisionCause        while {@code revising}: CUSTOMER_CHANGES (the customer asked for changes) or
     *                             SALES_WITHDRAWN (Sales took it back, audit round 2 C10) - the customer's
     *                             {@code status} reads CHANGES_REQUESTED for both, as their quote list does, so this is
     *                             what tells the two apart, as the quote card does; null otherwise
     * @param revisionNote         Sales' reason when they took it back, which the customer reads; null otherwise
     */
    record Quote(UUID id, String number, String kind, String baseNumber, String status, int revision,
                 boolean revising, Instant validUntil, Instant sentAt, String deliveryAddressLabel, UUID requestKey,
                 String revisionCause, String revisionNote) {

        /** As read before the request key and the revision's cause were named. */
        public Quote(UUID id, String number, String kind, String baseNumber, String status, int revision,
                     boolean revising, Instant validUntil, Instant sentAt, String deliveryAddressLabel) {
            this(id, number, kind, baseNumber, status, revision, revising, validUntil, sentAt,
                    deliveryAddressLabel, null, null, null);
        }
    }

    /** The order's contract now (its latest, cancelled ones left out unless none other). */
    record Contract(UUID id, String number, String status, int revision, LocalDate signBy, Instant sentAt) {
    }

    /** A supplementary quote applied to the order (flow audit §6.4). */
    record Amendment(String supplementNumber, Instant appliedAt) {
    }

    /**
     * One order placed from a quote of the project.
     *
     * @param quoteNumber the standard quote it was placed from
     * @param contract    its contract; null while there is none (or, for the customer, none sent)
     */
    record Order(UUID id, String number, String status, BigDecimal total, String currency, String quoteNumber,
                 Contract contract, List<Amendment> amendments) {

        public Order {
            amendments = amendments == null ? List.of() : List.copyOf(amendments);
        }
    }

    /** The project's quotes and orders, the newest first. */
    record Dossier(List<Quote> quotes, List<Order> orders) {

        public Dossier {
            quotes = List.copyOf(quotes);
            orders = List.copyOf(orders);
        }
    }

    /** The project's documents, as described on the interface; empty lists for a project with none. */
    Dossier ofProject(UUID projectId, boolean forCustomer);
}
