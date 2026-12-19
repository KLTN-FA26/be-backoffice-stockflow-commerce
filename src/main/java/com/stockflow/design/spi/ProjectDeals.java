package com.stockflow.design.spi;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The deals in progress of a design project (flow audit 2026-12-03 §2.4, §3.2, §3.4): the quotes drawn up for it that
 * are not settled yet, and the orders they became while their contract is not done. Implemented by {@code order}, which
 * {@code design} must not depend on; {@code design} maps its designs to SKUs itself, so nothing here joins a schema of
 * another module.
 *
 * <p>Read without a lock. A design move takes its design's draft row FOR UPDATE before it asks, and a quote line written
 * at the same time takes the same row FOR SHARE ({@code tg_quote_line_in_project}), so the two wait for each other.</p>
 */
public interface ProjectDeals {

    /** Where a deal stands, as {@code design} needs to tell the customer and to refuse a move. */
    enum Stage {
        /**
         * Quote rework 18/12: a pricing request still routed or costed, no quote drawn from it yet. Its designs are in
         * progress, but it takes no merge ask ({@code mergeRefusal = PRICING}): Sales revise the request instead. Its
         * {@code quoteId} is the pricing request's id, {@code quoteNumber} its number, and it is never sent.
         */
        PRICING,
        /** A quote still being drawn up, sent within its validity, asked to change, or accepted and not converted. */
        OPEN_QUOTE,
        /** A quote converted into an order that is not cancelled, whose contract nobody has signed yet. */
        UNSIGNED_ORDER,
        /** The order's contract is signed by the customer or by both sides: asking again is a reorder. */
        SIGNED_CONTRACT
    }

    /**
     * @param quoteNumber      shown to the customer only once the quote was sent ({@code sentEver}): before that it is
     *                         Sales' working copy
     * @param deliveryAddressId the customer's address the quote is delivered to, null when none was chosen yet
     * @param deliveryLabel    the address as the quote snapshot it, one line; null when none
     * @param orderNumber      the order it became; null before
     * @param contractStatus   the order's live contract status; null when it has none
     * @param mergeRefusal     why the deal takes no merge ask now (flow audit 2026-12-03 §4.2: {@code EXPIRED},
     *                         {@code ACCEPTED_CONVERT_FIRST}, {@code CUSTOMER_SIGNED}, {@code SIGNED}, {@code LEGACY},
     *                         {@code ORDER_NOT_DRAFT}, {@code ORDER_CANCELLED}, {@code PRICING}); null when it takes one - the address is
     *                         the caller's to compare ({@code OTHER_ADDRESS})
     * @param pendingMergeRequestId the merge ask waiting on this quote, if any (one per quote)
     * @param supplementQuoteId an {@code UNSIGNED_ORDER}'s open supplementary quote, the quote a merge ask into it
     *                         lands in (§6.3); null when the order has none open, and for any other stage. The deal's
     *                         own {@code quoteId} stays the base quote, which a merge ask locks and versions
     * @param supplementNumber that supplement's number, once it was sent to the customer; null before
     */
    record Deal(Stage stage, UUID quoteId, String quoteNumber, long quoteVersion, String quoteStatus, boolean sentEver,
                Instant validUntil, UUID deliveryAddressId, String deliveryLabel, UUID orderId, String orderNumber,
                String contractStatus, List<DealLine> lines, String mergeRefusal, UUID supplementQuoteId,
                String supplementNumber) {

        public Deal {
            lines = List.copyOf(lines);
        }

        /** A deal with no supplement named. */
        public Deal(Stage stage, UUID quoteId, String quoteNumber, long quoteVersion, String quoteStatus,
                    boolean sentEver, Instant validUntil, UUID deliveryAddressId, String deliveryLabel, UUID orderId,
                    String orderNumber, String contractStatus, List<DealLine> lines, String mergeRefusal) {
            this(stage, quoteId, quoteNumber, quoteVersion, quoteStatus, sentEver, validUntil, deliveryAddressId,
                    deliveryLabel, orderId, orderNumber, contractStatus, lines, mergeRefusal, null, null);
        }

        /** A deal as read before merge asks: it takes one. */
        public Deal(Stage stage, UUID quoteId, String quoteNumber, long quoteVersion, String quoteStatus,
                    boolean sentEver, Instant validUntil, UUID deliveryAddressId, String deliveryLabel, UUID orderId,
                    String orderNumber, String contractStatus, List<DealLine> lines) {
            this(stage, quoteId, quoteNumber, quoteVersion, quoteStatus, sentEver, validUntil, deliveryAddressId,
                    deliveryLabel, orderId, orderNumber, contractStatus, lines, null);
        }

        /** Whether the design is still in play: a move of one of its designs is refused, a new ask must choose. */
        public boolean open() {
            return stage == Stage.OPEN_QUOTE || stage == Stage.PRICING;
        }
    }

    /** A line of the deal: the customer SKU and its cartons (on the order once there is one). */
    record DealLine(String sku, int cartons) {
    }

    /**
     * Every deal in progress of each of {@code projectIds}, by project, in one statement; a project with none is absent.
     * Ordered by quote number within a project.
     */
    Map<UUID, List<Deal>> liveDeals(Collection<UUID> projectIds, Instant now);

    /**
     * A customer's ask to merge into {@code quoteId} (flow audit 2026-12-03 §4.3 step 3).
     *
     * @param customerUserId the customer's account, who asks
     * @param quoteVersion   the version of the quote the customer chose from {@code quote-options}
     * @param addressKey     the request's address key: the quote must be delivered there, or have no address yet
     * @param feedback       what the customer asks, in words, for a quote that was sent: it becomes their change request
     */
    record MergeAsk(UUID customerUserId, UUID customerId, UUID projectId, UUID quoteId, long quoteVersion,
                    UUID addressKey, String feedback) {
    }

    /**
     * The quote that will take the lines: {@code quoteId} itself, or the open supplementary quote of its order
     * ({@code quoteId} differs from {@code baseQuoteId}); null {@code quoteId} when the order has none yet - Sales open
     * one when they merge.
     */
    record MergeTarget(UUID baseQuoteId, UUID quoteId, String quoteNumber, String status, String baseQuoteNumber) {

        /** Without the number of the quote asked into. */
        public MergeTarget(UUID baseQuoteId, UUID quoteId, String quoteNumber, String status) {
            this(baseQuoteId, quoteId, quoteNumber, status, null);
        }
    }

    /**
     * Checks the quote takes the ask - locked FOR UPDATE after the customer's request (lock order L1) - and, when the
     * quote that will take it was sent, asks the changes for the customer (§4.3: the quote waits for Sales).
     *
     * @throws com.stockflow.common.error.BusinessException 404 for no quote of the customer's; 409
     *         {@code QUOTE_MERGE_TARGET_CHANGED} with {@code details.quoteVersion} when it moved since the customer chose;
     *         409 {@code QUOTE_MERGE_TARGET_INVALID} with {@code details.reason} when it takes no ask now
     */
    MergeTarget askMerge(MergeAsk ask);

    /**
     * The base quote of {@code quoteId} when it names a supplementary quote, else {@code quoteId} itself: the
     * quote-options name a SUPPLEMENT deal by its supplement (flow audit 2026-12-03 §3.4), while a merge ask locks and
     * versions the base quote (§6.3). Read without a lock: a supplement's base never changes.
     */
    UUID dealQuoteOf(UUID quoteId);
}
