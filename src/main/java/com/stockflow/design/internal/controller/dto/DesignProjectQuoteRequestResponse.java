package com.stockflow.design.internal.controller.dto;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * One quote asked over designs of a project (kltn-docs 12 §4.11, BR-21, BR-25): the project's name as the context the
 * sales staff see (BR-17), one delivery date, and a line per design - its status now, its own SKU once approved, the
 * cartons asked (a suggestion) and, for a design returned for changes, why. {@code status} is OPEN until a quote answers
 * it, the customer empties it, or the sales staff close it with {@code closeReason}; one is open per project at a time.
 * Sales quote it once {@code approvedCount} reaches {@code lineCount}.
 *
 * <p>R5-5: {@code closedOutcome}, {@code quoteId}, {@code quoteNumber}: what closed it. {@code version} moves with
 * every change of the request or its lines; the customer's edit of every line
 * ({@code POST /design-projects/{id}/quote-requests}) may name it, to be refused a request changed since.</p>
 *
 * <p>Flow audit 2026-12-03 §3: one request is open per project and delivery address. {@code deliveryAddressId} and
 * its one-line {@code deliveryAddressLabel}, read from the book now: null when none was asked for, or deleted since.</p>
 *
 * <p>Plan 2 of 2026-12-04, section C: {@code desiredDeliveryDates}, every delivery date the customer suggested when they
 * want several deliveries, ascending, the first being {@code desiredDeliveryDate}; left out when they did not.</p>
 *
 * <p>Quote rework 2026-12-18 (HOP-DONG-API §10): {@code desiredBatchCount}, how many deliveries they would like, and -
 * staff only, null on the customer's copy - {@code pricingRequest}, the pricing request Sales confirmed from it.</p>
 */
public record DesignProjectQuoteRequestResponse(UUID id, UUID projectId, String projectName, UUID customerId,
                                                String customerName, LocalDate desiredDeliveryDate, UUID requestedBy,
                                                Instant requestedAt, String status, Instant closedAt, UUID closedBy,
                                                List<Line> lines, String closedOutcome, UUID quoteId,
                                                String quoteNumber, String closeReason, int approvedCount,
                                                int lineCount, long version, UUID deliveryAddressId,
                                                String deliveryAddressLabel, Merge merge,
                                                List<LocalDate> desiredDeliveryDates, Integer desiredBatchCount,
                                                PricingRequest pricingRequest) {

    /** The pricing request Sales confirmed from the request: its newest live revision. */
    public record PricingRequest(UUID id, String requestNumber, String status) {
    }

    /**
     * Flow audit 2026-12-03 §4: the merge ask this request is - null on an ordinary request. {@code state} PENDING,
     * ABSORBED, DECLINED or WITHDRAWN; a quote's number is shown to the customer once that quote was sent.
     * {@code onExisting} is REPLACE / ADD by design id for the designs already on the quote.
     */
    public record Merge(UUID quoteId, String quoteNumber, String state, UUID mergedIntoQuoteId,
                        String mergedIntoQuoteNumber, String declineReason, Instant decidedAt,
                        java.util.Map<UUID, String> onExisting) {
    }


    /**
     * One design of the request.
     *
     * @param designStatus DRAFT (returned, with {@code returnReason}), SALES_REVIEW, PENDING_REVIEW, APPROVED or ARCHIVED
     * @param alreadyOn    where else it is quoted: a quote in progress, an order not signed (SUPPLEMENT), a signed
     *                     contract (a reorder); empty when nowhere
     */
    public record Line(UUID designId, String designName, String designStatus, String customerSku, int cartons,
                       String returnReason, List<AlreadyOn> alreadyOn) {
    }

    /**
     * Where a design is already asked or quoted (flow audit 2026-12-03 §3.2).
     *
     * @param where  REQUEST, MERGE_ASK (a merge ask waiting for Sales: {@code requestId}, and {@code quoteId} the
     *               quote it asks into), QUOTE, SUPPLEMENT or SIGNED_CONTRACT
     * @param number the quote's number, or the order's once there is one; null for a request and a quote never sent
     * @param quoteId the quote; for SUPPLEMENT the order's open supplementary quote, null while it has none
     * @param baseQuoteId for SUPPLEMENT the quote the order was placed from (what a merge ask names); null otherwise
     */
    public record AlreadyOn(String where, UUID requestId, UUID quoteId, String number, int cartons,
                            UUID baseQuoteId) {
    }
}
