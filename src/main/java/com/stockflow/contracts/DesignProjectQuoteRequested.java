package com.stockflow.contracts;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Published by the <b>design</b> module when a customer asks one quote over approved designs of a design project
 * (kltn-docs 12 §4.11, BR-21; 16 §4.2): one line per design, one delivery date. {@code notification} tells the sales
 * staff, until the chat module carries the request as a card of several lines. Facts only: no project or design name,
 * which the customer typed.
 *
 * @param requestId           the request
 * @param projectId           the project
 * @param customerId          whose project it is
 * @param lines               each approved design, its own SKU and the cartons asked - a suggestion (14 BR-22)
 * @param desiredDeliveryDate the delivery date they would like for all of it, or null
 * @param requestedAt         when they asked
 * @param deliveryAddressId   the SHIPPING address asked for (flow audit 2026-12-03 §3); null when none
 * @param mergeQuoteId        on a merge ask (§4.3), the quote the customer asked to merge into; null otherwise
 * @param effectiveQuoteId    on a merge ask, the quote that will take the lines - the quote itself, or the open
 *                            supplementary quote of its order; null otherwise, or before there is one
 * @param conversationId      the chat conversation the customer asked from, so the card lands there; null when none
 * @param mergeQuoteNumber    audit Q4: on a merge ask, the number of {@code mergeQuoteId}, which the notice to Sales
 *                            names; null otherwise, or from a publisher before the field
 * @param desiredDeliveryDates plan 2 of 2026-12-04, section C: every delivery date the customer suggested when they want
 *                            several deliveries, ascending, the first being {@code desiredDeliveryDate}; null when they
 *                            did not (never empty, so an event without them reads and serialises as before the field)
 */
public record DesignProjectQuoteRequested(UUID requestId, UUID projectId, UUID customerId, List<Line> lines,
                                          LocalDate desiredDeliveryDate, Instant requestedAt, UUID deliveryAddressId,
                                          UUID mergeQuoteId, UUID effectiveQuoteId, UUID conversationId,
                                          String mergeQuoteNumber, List<LocalDate> desiredDeliveryDates) {

    public DesignProjectQuoteRequested {
        lines = List.copyOf(lines);
        desiredDeliveryDates = desiredDeliveryDates == null || desiredDeliveryDates.isEmpty() ? null
                : List.copyOf(desiredDeliveryDates);
    }

    /** Without the delivery dates suggested (plan 2 of 2026-12-04, section C). */
    public DesignProjectQuoteRequested(UUID requestId, UUID projectId, UUID customerId, List<Line> lines,
                                       LocalDate desiredDeliveryDate, Instant requestedAt, UUID deliveryAddressId,
                                       UUID mergeQuoteId, UUID effectiveQuoteId, UUID conversationId,
                                       String mergeQuoteNumber) {
        this(requestId, projectId, customerId, lines, desiredDeliveryDate, requestedAt, deliveryAddressId,
                mergeQuoteId, effectiveQuoteId, conversationId, mergeQuoteNumber, null);
    }

    /** Without the merge quote's number (audit Q4). */
    public DesignProjectQuoteRequested(UUID requestId, UUID projectId, UUID customerId, List<Line> lines,
                                       LocalDate desiredDeliveryDate, Instant requestedAt, UUID deliveryAddressId,
                                       UUID mergeQuoteId, UUID effectiveQuoteId, UUID conversationId) {
        this(requestId, projectId, customerId, lines, desiredDeliveryDate, requestedAt, deliveryAddressId,
                mergeQuoteId, effectiveQuoteId, conversationId, null);
    }

    /** An ordinary request, as published before merge asks (flow audit 2026-12-03 §9). */
    public DesignProjectQuoteRequested(UUID requestId, UUID projectId, UUID customerId, List<Line> lines,
                                       LocalDate desiredDeliveryDate, Instant requestedAt) {
        this(requestId, projectId, customerId, lines, desiredDeliveryDate, requestedAt, null, null, null, null);
    }

    /** Whether the customer asked to merge into a quote rather than for a quote of its own. */
    public boolean mergeAsk() {
        return mergeQuoteId != null;
    }

    /** One approved design of the request. */
    public record Line(UUID designId, String customerSku, int cartons) {
    }
}
