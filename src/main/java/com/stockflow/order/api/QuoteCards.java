package com.stockflow.order.api;

import com.stockflow.common.security.CurrentUser;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * A quote as the chat's cards show it, and the quote's own operations a card takes (kltn-docs 16 §4.2 step 5, §4.3
 * step 7, BR-03, BR-11): the chat changes no quote itself - accepting, asking for changes and drawing up a draft from a
 * quote request are this module's operations, with this module's checks, called on behalf of whoever pressed the card.
 */
public interface QuoteCards {

    /**
     * One line of a quote.
     *
     * @param cartons         cartons proposed
     * @param unitPrice       the price of one piece at the proposed cartons; null while the line is not priced
     * @param acceptedCartons cartons the customer accepted; null until then
     * @param name            what the line is called on the card (flow audit 2026-12-03 round 3, G2): the design the
     *                        SKU was made to, else its product and variant - "product (variant)" - else the SKU code;
     *                        a customer does not know their SKUs by code
     * @param designName      the design's name; null for a SKU made to none
     * @param productName     the product the SKU belongs to; null when the product module does not know it
     * @param variantName     the SKU's own (variant) name; null for an unknown SKU
     */
    record Line(UUID id, int lineNo, String sku, Integer cartons, Integer unitsPerCarton, int units,
                BigDecimal unitPrice, BigDecimal lineTotal, Integer acceptedCartons, String name, String designName,
                String productName, String variantName) {

        /** A line named by its SKU only, as read before the card named its goods. */
        public Line(UUID id, int lineNo, String sku, Integer cartons, Integer unitsPerCarton, int units,
                    BigDecimal unitPrice, BigDecimal lineTotal, Integer acceptedCartons) {
            this(id, lineNo, sku, cartons, unitsPerCarton, units, unitPrice, lineTotal, acceptedCartons, sku, null,
                    null, null);
        }
    }

    /**
     * A quote as of now: a sent quote past its validity reads {@code EXPIRED}.
     *
     * @param status        the order module's name: DRAFT, SENT, ACCEPTED, CHANGES_REQUESTED, EXPIRED, CANCELLED,
     *                      CONVERTED
     * @param proposedTotal the total with tax at the proposed cartons; null while a part of it is unknown
     * @param convertedOrderId     the order it became, once the customer can open it: null while that order is a
     *                             DRAFT, which the customer does not see until its contract is sent (17 §5.2) - a card
     *                             linking to it led them to a page that does not exist for them
     * @param convertedOrderNumber with {@code convertedOrderId}
     * @param version       what an answer to it names (the quote refuses one to a version the customer did not see)
     */
    /**
     * @param projectId     the design project of the quote (flow audit 2026-12-03 §2); null on a legacy quote
     * @param projectName   its name
     * @param revisionCause why a quote that was sent is a draft again - CUSTOMER_CHANGES or SALES_WITHDRAWN - else null
     * @param revisionNote  the reason Sales gave the customer when they took it back (flow audit §5.3)
     * @param kind          STANDARD, or SUPPLEMENT for a supplementary quote amending an order (design §6, 7.6)
     * @param baseNumber    a supplement's base quote's number, the quote its order was placed from; null otherwise
     */
    record Card(UUID id, String number, UUID customerId, String status, int revision, Instant validUntil,
                LocalDate requestedDeliveryDate, List<Line> lines, BigDecimal proposedTotal, BigDecimal acceptedTotal,
                UUID convertedOrderId, String convertedOrderNumber, UUID sentBy, Instant sentAt, long version,
                UUID projectId, String projectName, String revisionCause, String revisionNote, String kind,
                String baseNumber) {

        /** A standard quote, as read before supplements were named on the card. */
        public Card(UUID id, String number, UUID customerId, String status, int revision, Instant validUntil,
                    LocalDate requestedDeliveryDate, List<Line> lines, BigDecimal proposedTotal,
                    BigDecimal acceptedTotal, UUID convertedOrderId, String convertedOrderNumber, UUID sentBy,
                    Instant sentAt, long version, UUID projectId, String projectName, String revisionCause,
                    String revisionNote) {
            this(id, number, customerId, status, revision, validUntil, requestedDeliveryDate, lines, proposedTotal,
                    acceptedTotal, convertedOrderId, convertedOrderNumber, sentBy, sentAt, version, projectId,
                    projectName, revisionCause, revisionNote, "STANDARD", null);
        }

        public Card(UUID id, String number, UUID customerId, String status, int revision, Instant validUntil,
                    LocalDate requestedDeliveryDate, List<Line> lines, BigDecimal proposedTotal,
                    BigDecimal acceptedTotal, UUID convertedOrderId, String convertedOrderNumber, UUID sentBy,
                    Instant sentAt, long version) {
            this(id, number, customerId, status, revision, validUntil, requestedDeliveryDate, lines, proposedTotal,
                    acceptedTotal, convertedOrderId, convertedOrderNumber, sentBy, sentAt, version, null, null, null,
                    null);
        }

        /** Sent to the customer and a draft again: Sales are revising it (flow audit §5.3). */
        public boolean revising() {
            return "DRAFT".equals(status) && sentAt != null;
        }

        /**
         * Whether the customer's portal shows this quote, so its prices are the customer's to read: not a DRAFT (never
         * sent, or a revision being written) and not CANCELLED (which a draft may become without ever being sent) -
         * the order module's own rule, {@code QuoteStatus.seenByCustomer}, which {@code QuoteCardSeenByCustomerTest}
         * keeps this in step with. Published for the assistant's reply draft, which must not quote a price the
         * customer never got.
         */
        public boolean seenByCustomer() {
            return !"DRAFT".equals(status) && !"CANCELLED".equals(status);
        }
    }

    /**
     * A draft quote prefilled from a customer's quote request (14 BR-22): their own SKUs at the cartons they asked - a
     * suggestion - and the delivery date they would like.
     *
     * @param requestId what makes the draft once only: drawing it up again with the same id answers the first draft
     */
    /**
     * @param projectId         the design project the quote is drawn up for (flow audit 2026-12-03 §2): required
     * @param deliveryAddressId the customer's SHIPPING address the request asked to deliver to, taken as the draft's
     *                          first delivery address (decision Q15); null for none
     * @param suggestedDeliveryDates plan 2 of 2026-12-04, section C: the delivery dates the request suggested, one per
     *                          delivery, ascending: the draft plans as many deliveries, and the contract of its order
     *                          offers them; empty when the request asked one date or none
     */
    record Draft(UUID requestId, UUID customerId, UUID projectId, List<DraftLine> lines,
                 LocalDate requestedDeliveryDate, Instant validUntil, UUID deliveryAddressId,
                 List<LocalDate> suggestedDeliveryDates) {

        public Draft {
            suggestedDeliveryDates = suggestedDeliveryDates == null ? List.of() : List.copyOf(suggestedDeliveryDates);
        }

        /** With no delivery dates suggested. */
        public Draft(UUID requestId, UUID customerId, UUID projectId, List<DraftLine> lines,
                     LocalDate requestedDeliveryDate, Instant validUntil, UUID deliveryAddressId) {
            this(requestId, customerId, projectId, lines, requestedDeliveryDate, validUntil, deliveryAddressId,
                    List.of());
        }
    }

    record DraftLine(String sku, int cartons) {
    }

    Optional<Card> quote(UUID quoteId);

    /**
     * The card of the quote an order was converted from; empty for an order no quote became. What the chat redraws when
     * the order's contract moves: the order becomes the customer's to open when its contract is sent, and theirs no
     * longer when the contract is cancelled back to a draft, so the quote's card links to it or stops.
     */
    Optional<Card> quoteOfOrder(UUID orderId);

    /**
     * The customer accepts on the card, as on the quote's page.
     *
     * @param cartons per line id; a line not named is accepted at its proposed cartons
     * @throws com.stockflow.common.error.BusinessException the quote's own refusals: {@code QUOTE_EXPIRED},
     *         {@code INVALID_QUOTE_TRANSITION}, {@code OPTIMISTIC_LOCK}...
     */
    Card accept(CurrentUser customer, UUID quoteId, long version, Map<UUID, Integer> cartons);

    /** The customer asks for changes on the card, as on the quote's page. */
    Card requestChanges(CurrentUser customer, UUID quoteId, long version, String feedback);

    /**
     * Sales draw up a DRAFT quote from a quote request: lines priced from the customer's own price where there is one,
     * left for Sales to price otherwise.
     */
    Card draft(CurrentUser staff, Draft draft);
}
