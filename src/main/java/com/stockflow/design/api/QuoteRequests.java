package com.stockflow.design.api;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * A customer's quote requests as the chat's quote request card shows them (kltn-docs 16 §4.2 step 5, BR-11): what was
 * asked and each design on it as it is now - its status read here, never decided in the chat (BR-03). A quote is asked
 * only over a design project (owner decision 2026-12-01; the request on a single design is gone). Closing a request
 * answered by a quote is this module's operation too.
 */
public interface QuoteRequests {

    /**
     * One design of a project request: approved, waiting for review, or returned for changes (12 BR-25).
     *
     * @param designStatus DRAFT (returned, with {@code returnReason}), SALES_REVIEW, PENDING_REVIEW, APPROVED or ARCHIVED
     * @param customerSku  the customer's own SKU, once the design is approved; null before
     * @param returnReason the reviewer's notes of a design returned for changes; null otherwise
     * @param statusSince  since when the design has been in {@code designStatus} (B4.1, KE-HOACH 8.1): the submission
     *                     for SALES_REVIEW, Sales' forwarding for PENDING_REVIEW (the submission for a design forwarded
     *                     before review rounds were kept), the decision for APPROVED and for a returned DRAFT, the
     *                     latest of its creation, submission and return for any other DRAFT, the deletion for ARCHIVED;
     *                     what the quote request progress shows as "since" and nothing else decides by
     */
    record ProjectLine(UUID designId, String designName, String designStatus, String customerSku, int cartons,
                       String returnReason, Instant statusSince) {

        /** A line read without the time of its status. */
        public ProjectLine(UUID designId, String designName, String designStatus, String customerSku, int cartons,
                           String returnReason) {
            this(designId, designName, designStatus, customerSku, cartons, returnReason, null);
        }

        /** A line with no return reason, as read before BR-25. */
        public ProjectLine(UUID designId, String designName, String designStatus, String customerSku, int cartons) {
            this(designId, designName, designStatus, customerSku, cartons, null);
        }

        public boolean approved() {
            return "APPROVED".equals(designStatus);
        }
    }

    /**
     * A request over several designs of a project, one delivery date for all; quoted once every line is approved.
     *
     * @param status      OPEN or CLOSED (answered by Sales, emptied by the customer, or closed by Sales with a reason)
     * @param closeReason why a salesperson closed it without a quote (12 BR-25.3); null otherwise
     * @param deliveryAddressId the customer's SHIPPING address the goods go to (flow audit 2026-12-03 §3): what the
     *                    quote drawn from it starts with; null when none was asked for, or it was deleted since
     * @param deliveryAddressLabel that address as the customer reads it; null with it
     * @param merge       the merge ask it is, when it is one (flow audit 2026-12-03 §4): the quote it asks to join and
     *                    what Sales decided; null for an ordinary request
     * @param desiredDeliveryDates plan 2 of 2026-12-04, section C: every delivery date the customer suggested when they
     *                    want several deliveries, ascending, the first being {@code desiredDeliveryDate}; empty otherwise
     * @param desiredBatchCount how many deliveries the customer would like (HOP-DONG-API §10); null when not asked
     */
    record ProjectRequest(UUID id, UUID projectId, String projectName, UUID customerId, LocalDate desiredDeliveryDate,
                          Instant requestedAt, String status, List<ProjectLine> lines, String closeReason,
                          UUID deliveryAddressId, String mergeState, String deliveryAddressLabel, Merge merge,
                          List<LocalDate> desiredDeliveryDates, Integer desiredBatchCount) {

        public ProjectRequest {
            desiredDeliveryDates = desiredDeliveryDates == null ? List.of() : List.copyOf(desiredDeliveryDates);
        }

        /** With no batch count asked (quote rework 2026-12-18, HOP-DONG-API §10). */
        public ProjectRequest(UUID id, UUID projectId, String projectName, UUID customerId,
                              LocalDate desiredDeliveryDate, Instant requestedAt, String status,
                              List<ProjectLine> lines, String closeReason, UUID deliveryAddressId,
                              String mergeState, String deliveryAddressLabel, Merge merge,
                              List<LocalDate> desiredDeliveryDates) {
            this(id, projectId, projectName, customerId, desiredDeliveryDate, requestedAt, status, lines, closeReason,
                    deliveryAddressId, mergeState, deliveryAddressLabel, merge, desiredDeliveryDates, null);
        }

        /** With no delivery dates suggested (plan 2 of 2026-12-04, section C). */
        public ProjectRequest(UUID id, UUID projectId, String projectName, UUID customerId,
                              LocalDate desiredDeliveryDate, Instant requestedAt, String status,
                              List<ProjectLine> lines, String closeReason, UUID deliveryAddressId,
                              String mergeState, String deliveryAddressLabel, Merge merge) {
            this(id, projectId, projectName, customerId, desiredDeliveryDate, requestedAt, status, lines, closeReason,
                    deliveryAddressId, mergeState, deliveryAddressLabel, merge, List.of());
        }

        /** As read before the address label and the merge's details were named. */
        public ProjectRequest(UUID id, UUID projectId, String projectName, UUID customerId,
                              LocalDate desiredDeliveryDate, Instant requestedAt, String status,
                              List<ProjectLine> lines, String closeReason, UUID deliveryAddressId,
                              String mergeState) {
            this(id, projectId, projectName, customerId, desiredDeliveryDate, requestedAt, status, lines, closeReason,
                    deliveryAddressId, mergeState, null, null);
        }

        /** An ordinary request (flow audit 2026-12-03 §4.1: {@code mergeState} NONE). */
        public ProjectRequest(UUID id, UUID projectId, String projectName, UUID customerId,
                              LocalDate desiredDeliveryDate, Instant requestedAt, String status,
                              List<ProjectLine> lines, String closeReason, UUID deliveryAddressId) {
            this(id, projectId, projectName, customerId, desiredDeliveryDate, requestedAt, status, lines, closeReason,
                    deliveryAddressId, "NONE");
        }

        /** A merge ask still waiting for Sales: it is answered by merging or declining, never by a quote of its own. */
        public boolean mergePending() {
            return "PENDING".equals(mergeState);
        }

        /** A request asked with no delivery address. */
        public ProjectRequest(UUID id, UUID projectId, String projectName, UUID customerId,
                              LocalDate desiredDeliveryDate, Instant requestedAt, String status,
                              List<ProjectLine> lines, String closeReason) {
            this(id, projectId, projectName, customerId, desiredDeliveryDate, requestedAt, status, lines, closeReason,
                    null);
        }

        /** A request with no close reason, as read before BR-25. */
        public ProjectRequest(UUID id, UUID projectId, String projectName, UUID customerId,
                              LocalDate desiredDeliveryDate, Instant requestedAt, String status,
                              List<ProjectLine> lines) {
            this(id, projectId, projectName, customerId, desiredDeliveryDate, requestedAt, status, lines, null);
        }

        /** How many of its lines are approved: the card's "approved x/y". */
        public int approvedCount() {
            return (int) lines.stream().filter(ProjectLine::approved).count();
        }
    }

    /**
     * A merge ask's quote and decision (flow audit 2026-12-03 §4), numbers as the order module names them.
     *
     * @param quoteSent           whether the quote asked to join was ever sent: a number the customer never saw is not
     *                            shown to them
     * @param state               PENDING, ABSORBED, DECLINED or WITHDRAWN
     * @param declineReason       why Sales (or the system, the quote having ended) declined it; null otherwise. Typed by
     *                            a person: shown on the card, never put into a bell (Inbox rule)
     */
    record Merge(UUID quoteId, String quoteNumber, boolean quoteSent, String state, UUID mergedIntoQuoteId,
                 String mergedIntoQuoteNumber, boolean mergedIntoSent, String declineReason, Instant decidedAt) {
    }

    Optional<ProjectRequest> projectRequest(UUID requestId);

    /**
     * Every quote request of the project, the newest first, whoever asks: the chat's project dossier (design §7.4),
     * which checks the reader may see the project's customer first.
     */
    List<ProjectRequest> ofProject(UUID projectId);

    /**
     * The project request locked after its project, read as it is now: what Sales draw a quote from, in their own
     * transaction, so that no line is added, changed or dropped - and no design leaves it - while they do (BR-25.2).
     * Empty for no such request.
     */
    Optional<ProjectRequest> lockProjectRequest(UUID requestId);

    /**
     * The open project requests naming the design - one per delivery address at most (flow audit 2026-12-03 §3) - in
     * id order: their cards follow the design's review (16 §4.2).
     */
    List<UUID> openProjectRequestsOf(UUID designId);

    /**
     * Sales answered a project's request with one quote of every design on it (14 BR-22): closed, so the project asks
     * again for its next order with a new one, and the request no longer reads as waiting in the request lists.
     * Closing a closed request changes nothing.
     */
    void closeProject(UUID requestId, UUID salesUserId);

    /**
     * Decision of 19/12/2026: the pricing request Sales confirmed from the project request was cancelled (not superseded
     * by a revision): the request is OPEN again, in the caller's transaction, so Sales confirm it anew. Nothing changes
     * for a request open already, merged into a quote, or whose project has another request open for the same address.
     *
     * @return whether it opened again
     */
    boolean reopenProject(UUID requestId);

    // ---- merge asks (flow audit 2026-12-03 §4)

    /** A line of a merge ask; {@code onExisting} REPLACE / ADD for a design already on the quote, else null. */
    record MergeAskLine(UUID designId, String designName, String customerSku, int cartons, String onExisting) {
    }

    /**
     * A customer's ask to merge designs into a quote.
     *
     * @param quoteId    the quote the customer asked to merge into
     * @param state      PENDING, ABSORBED, DECLINED or WITHDRAWN
     * @param addressKey the address asked for, or the zero UUID with none: what the quote's address must be
     */
    record MergeAsk(UUID requestId, UUID projectId, UUID customerId, UUID quoteId, String state,
                    UUID mergedIntoQuoteId, UUID deliveryAddressId, UUID addressKey, String deliveryAddressLabel,
                    LocalDate desiredDeliveryDate, Instant requestedAt, List<MergeAskLine> lines,
                    List<LocalDate> desiredDeliveryDates) {

        public MergeAsk {
            lines = List.copyOf(lines);
            desiredDeliveryDates = desiredDeliveryDates == null ? List.of() : List.copyOf(desiredDeliveryDates);
        }

        /** With no delivery dates suggested (plan 2 of 2026-12-04, section C). */
        public MergeAsk(UUID requestId, UUID projectId, UUID customerId, UUID quoteId, String state,
                        UUID mergedIntoQuoteId, UUID deliveryAddressId, UUID addressKey, String deliveryAddressLabel,
                        LocalDate desiredDeliveryDate, Instant requestedAt, List<MergeAskLine> lines) {
            this(requestId, projectId, customerId, quoteId, state, mergedIntoQuoteId, deliveryAddressId, addressKey,
                    deliveryAddressLabel, desiredDeliveryDate, requestedAt, lines, List.of());
        }

        public boolean pending() {
            return "PENDING".equals(state);
        }
    }

    /**
     * The request locked after its project (lock order L2: before the quote), as a merge ask; empty for no request, or
     * one that is not a merge ask.
     */
    Optional<MergeAsk> lockMergeAsk(UUID requestId);

    /** The merge asks waiting on any of {@code quoteIds} (one per quote at most), unlocked: what a quote view shows. */
    List<MergeAsk> pendingMergeAsks(java.util.Collection<UUID> quoteIds);

    /**
     * Sales merged the ask into {@code intoQuoteId}: the request closes as merged, its card and the customer follow.
     * Merging into the same quote again changes nothing.
     */
    void closeMerged(UUID requestId, UUID intoQuoteId, UUID salesUserId);

    /**
     * Sales declined the ask, saying why: it becomes the ordinary request of its address, or closes when that address
     * has one open (decision Q12).
     */
    void declineMerge(UUID requestId, String reason, UUID salesUserId);
}
