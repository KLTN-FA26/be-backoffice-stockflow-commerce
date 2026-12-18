package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.QuoteStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Read side of quotes: the list and the history of one quote. */
public interface QuoteSearch {

    /**
     * @param customerId          forced to the caller's own customer for a portal user
     * @param seenByCustomerOnly  true for a portal user: drafts and quotes cancelled before sending are
     *                            Sales' working copies and are not shown; one cancelled after it was sent is
     * @param now                 the moment the statuses are read at: a SENT quote whose validity ended by then is
     *                            EXPIRED for the filter, as every read reports it, before the sweep writes it down
     * @param priceReviewPendingOnly 14 BR-10: only drafts waiting for the Sales Manager to approve their prices
     * @param customerIds        only the quotes of these customers (role screens Q-1); null is any customer. Never
     *                           empty: a caller who answers for no customer is answered without a read, and an empty
     *                           set here is refused loudly rather than read. Ids of {@code customer :: api}'s, matched in
     *                           this schema: no other schema is joined
     * @param validUntilBefore   only the quotes whose validity ends before this moment; null is no bound
     * @param projectId          only the quotes of this design project (flow audit 2026-12-03 §2.3); null is any
     * @param legacyOnly         only the quotes with no project
     */
    record Criteria(UUID customerId, List<QuoteStatus> statuses, String number, boolean seenByCustomerOnly,
                    Instant now, boolean priceReviewPendingOnly, java.util.Collection<UUID> customerIds,
                    Instant validUntilBefore, UUID projectId, boolean legacyOnly) {

        public Criteria(UUID customerId, List<QuoteStatus> statuses, String number, boolean seenByCustomerOnly,
                        Instant now, boolean priceReviewPendingOnly, java.util.Collection<UUID> customerIds,
                        Instant validUntilBefore) {
            this(customerId, statuses, number, seenByCustomerOnly, now, priceReviewPendingOnly, customerIds,
                    validUntilBefore, null, false);
        }

        public Criteria {
            if (customerIds != null && customerIds.isEmpty()) {
                throw new IllegalArgumentException(
                        "No customer to list: a caller who answers for none is answered without a read");
            }
            customerIds = customerIds == null ? null : List.copyOf(customerIds);
        }

        public Criteria(UUID customerId, List<QuoteStatus> statuses, String number, boolean seenByCustomerOnly,
                        Instant now, boolean priceReviewPendingOnly) {
            this(customerId, statuses, number, seenByCustomerOnly, now, priceReviewPendingOnly, null, null);
        }

        public Criteria(UUID customerId, List<QuoteStatus> statuses, String number, boolean seenByCustomerOnly,
                        Instant now) {
            this(customerId, statuses, number, seenByCustomerOnly, now, false);
        }
    }

    /** @param priceReviewPending 14 BR-10: the draft waits for the Sales Manager to approve its prices */
    record Row(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
               Instant validUntil, Instant sentAt, UUID convertedOrderId,
               Instant createdAt, String createdBy, long version, boolean priceReviewPending, UUID projectId,
               String kind, UUID baseQuoteId) {

        public Row(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                   Instant validUntil, Instant sentAt, UUID convertedOrderId, Instant createdAt, String createdBy,
                   long version, boolean priceReviewPending, UUID projectId) {
            this(id, quoteNumber, customerId, status, revision, validUntil, sentAt, convertedOrderId, createdAt,
                    createdBy, version, priceReviewPending, projectId, "STANDARD", null);
        }

        public Row(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                   Instant validUntil, Instant sentAt, UUID convertedOrderId, Instant createdAt, String createdBy,
                   long version, boolean priceReviewPending) {
            this(id, quoteNumber, customerId, status, revision, validUntil, sentAt, convertedOrderId, createdAt,
                    createdBy, version, priceReviewPending, null);
        }

        public Row(UUID id, String quoteNumber, UUID customerId, QuoteStatus status, int revision,
                   Instant validUntil, Instant sentAt, UUID convertedOrderId, Instant createdAt, String createdBy,
                   long version) {
            this(id, quoteNumber, customerId, status, revision, validUntil, sentAt, convertedOrderId, createdAt,
                    createdBy, version, false);
        }
    }

    record Transition(int revision, QuoteStatus fromStatus, QuoteStatus toStatus, String reason, String offer,
                      Instant changedAt, UUID changedBy) {
    }

    Page<Row> search(Criteria criteria, Pageable pageable);

    /**
     * The quotes of one stored status that {@link #search} would find, counted.
     *
     * @param total              all of them
     * @param pastValidity       of those, SENT and past their validity at {@link Criteria#now}: read as EXPIRED
     * @param sent               of those, sent at least once ({@code sent_at} set): a DRAFT among them is a revision being
     *                           written, which the customer reads as CHANGES_REQUESTED
     * @param priceReviewPending of those, waiting for the Sales Manager to approve their prices (14 BR-10)
     */
    record StatusCount(QuoteStatus status, long total, long pastValidity, long sent, long priceReviewPending) {
    }

    /**
     * {@link #search}'s quotes under the same criteria, counted per stored status in one grouped statement; a status
     * with none is absent. The caller reads each as its list does.
     */
    List<StatusCount> statusCounts(Criteria criteria);

    /** Oldest first. */
    List<Transition> history(UUID quoteId);

    /** {@link #history} of each of {@code quoteIds} in one statement; a quote with no history is not a key. */
    java.util.Map<UUID, List<Transition>> histories(java.util.Collection<UUID> quoteIds);

    /** Audit fields of one quote, for the detail view. */
    java.util.Optional<Row> findRow(UUID quoteId);

    /** The order a converted quote became and that order's live contract (flow audit 2026-12-03 §4.2, §6.3). */
    record OrderOfQuote(UUID orderId, String orderNumber, String orderStatus, UUID contractId, String contractStatus) {
    }

    /** The order {@code quoteId} was converted into, with its live contract's status; empty before conversion. */
    java.util.Optional<OrderOfQuote> orderOfQuote(UUID quoteId);

    /**
     * The validity of the offer each quote was last sent with, as its latest SENT history row kept it - what a quote
     * Sales are revising is listed with to its customer. One statement for all of them; a quote never sent with an offer
     * on its history is not a key.
     */
    java.util.Map<UUID, Instant> lastSentValidUntil(java.util.Collection<UUID> quoteIds);

    /** The number and status of an order a quote was converted into. */
    record ConvertedOrderRef(UUID orderId, String orderNumber, String status) {
    }

    /**
     * The number and status of each of {@code orderIds}, in one statement: a page of quotes names the order each became
     * without a read per row. An unknown id is not a key.
     */
    java.util.Map<UUID, ConvertedOrderRef> convertedOrders(java.util.Collection<UUID> orderIds);

    /** The quote an order was converted from; empty for an order no quote became. */
    java.util.Optional<UUID> quoteConvertedInto(UUID orderId);

    /**
     * Owner decision 2026-12-06: what the order's own quote - the standard quote converted into it, never a supplement -
     * says about where the order ships from and who drew it up, in one statement.
     *
     * @param originWarehouseId the warehouse its freight was priced from: its own (VC-9), else - a quote drawn from a
     *                          pricing request carries none, its cost includes the freight (ADR-0022) - the warehouse
     *                          of its request's locked route; null on a quote with neither
     * @param salesOwnerId      the customer's Sales owner when it was drawn up (14 BR-26); null when it had none
     * @param draftedBy         who drew it up: the user of its first history row (into DRAFT); null if unrecorded
     * @param sentBy            who sent it last
     */
    record QuoteOfOrder(UUID quoteId, String quoteNumber, UUID originWarehouseId, UUID salesOwnerId, UUID draftedBy,
                        UUID sentBy) {
    }

    /** {@link QuoteOfOrder} of the quote the order was converted from; empty for an order no quote became. */
    java.util.Optional<QuoteOfOrder> quoteOfOrder(UUID orderId);

    /**
     * CT2: the deliveries planned by the quote an order was converted from (QF); empty for an order no quote became and
     * for a quote without the plan. The plan as the quote holds it - accepted, so as last sent.
     */
    java.util.Optional<Integer> plannedDeliveryBatchesOf(UUID orderId);

    /**
     * Plan 2 of 2026-12-04, section C: the delivery dates the customer suggested on the requests the quote an order was
     * converted from answers, ascending; empty for an order no quote became, or none suggested.
     */
    List<java.time.LocalDate> suggestedDeliveryDatesOf(UUID orderId);

    /**
     * A quote by the request id it was created under; {@code sentAt} is when it was first sent, null before;
     * {@code status} its {@code QuoteStatus} name.
     */
    record ByRequest(UUID requestId, UUID quoteId, String quoteNumber, Instant sentAt, String status) {
    }

    /** The quotes created under any of {@code requestIds}, one statement ({@code uk} on request_id: one each). */
    List<ByRequest> byRequestIds(java.util.Collection<UUID> requestIds);

    /** The quotes {@code quoteIds}, one statement; {@code requestId} is each one's own request id. */
    List<ByRequest> byIds(java.util.Collection<UUID> quoteIds);

    /**
     * One carton line of a quote of a design project that is still in play (flow audit 2026-12-03 §2.4): the quote, the
     * order it became and that order's live contract, and the line ({@code sku} null for a quote with no carton line).
     * {@code cartons} is what was accepted once there is an acceptance, else what is proposed.
     */
    record DealLineRow(UUID projectId, UUID quoteId, String quoteNumber, long quoteVersion, QuoteStatus status,
                       Instant sentAt, Instant validUntil, UUID deliveryAddressId, String deliveryLabel, UUID orderId,
                       String orderNumber, String contractStatus, String sku, Integer cartons, String orderStatus,
                       UUID supplementQuoteId, String supplementNumber) {
    }

    /**
     * The carton lines of every quote of {@code projectIds} that is not settled - DRAFT, SENT, CHANGES_REQUESTED or
     * ACCEPTED, or CONVERTED into an order not cancelled whose live contract is absent, unsigned or signed but not done -
     * in one statement, by quote number then line. A SENT quote past its validity is returned; the caller judges it.
     */
    List<DealLineRow> projectDealLines(java.util.Collection<UUID> projectIds);

    /** The base quote of {@code quoteId} when it is a supplementary quote; empty for a standard quote or none. */
    java.util.Optional<UUID> baseOfSupplement(UUID quoteId);
}
