package com.stockflow.order.internal.domain;

import java.util.Set;
import java.util.UUID;

/**
 * Which quote takes a customer's merge ask (flow audit 2026-12-03 §4.2), one table for the two readers: the quote
 * options the customer chooses from ({@code ProjectDeals.liveDeals}) and the ask itself ({@code askMerge}), so what the
 * customer was offered is what is accepted. Pure: the caller reads the quote, its order and the order's live contract.
 *
 * <p>A quote still being worked on takes it - a draft (even one waiting for its price review, which merging withdraws),
 * one sent and still valid (the system asks its changes for the customer), one the customer asked to change. A quote
 * accepted but not converted does not (Q13): Sales convert it and the merge goes into a supplementary quote. A converted
 * quote takes it while its order may still change - DRAFT or PENDING_CONTRACT, no side signed (§6). A legacy quote, of
 * no project, takes none (decision 9.5).</p>
 */
public final class MergeTargets {

    /** Reasons, as {@code details.reason} and the quote options name them. */
    public static final String LEGACY = "LEGACY";
    public static final String EXPIRED = "EXPIRED";
    public static final String CANCELLED = "CANCELLED";
    public static final String ACCEPTED_CONVERT_FIRST = "ACCEPTED_CONVERT_FIRST";
    public static final String CUSTOMER_SIGNED = "CUSTOMER_SIGNED";
    public static final String SIGNED = "SIGNED";
    public static final String ORDER_NOT_DRAFT = "ORDER_NOT_DRAFT";
    public static final String ORDER_CANCELLED = "ORDER_CANCELLED";
    public static final String OTHER_ADDRESS = "OTHER_ADDRESS";
    public static final String SUPPLEMENT = "SUPPLEMENT";

    /** Orders a supplementary quote may still change (§6.3 step 2). */
    private static final Set<String> AMENDABLE_ORDERS = Set.of("DRAFT", "PENDING_CONTRACT");
    /** Contracts that leave the order open to a supplementary quote: none signed by anyone. */
    private static final Set<String> UNSIGNED_CONTRACTS = Set.of("DRAFT", "SENT", "CANCELLED");

    private MergeTargets() {
    }

    /**
     * What the quote is, as the table reads it.
     *
     * @param supplement     a supplementary quote: the customer merges into the quote it supplements, never into it
     * @param legacy         drawn up before projects ({@code project_id IS NULL})
     * @param expired        sent and past its validity now ({@code statusAt == EXPIRED}), whatever is stored
     * @param orderStatus    the order a CONVERTED quote became; null otherwise
     * @param contractStatus that order's live contract; null when it has none
     */
    public record Target(QuoteStatus status, boolean supplement, boolean legacy, boolean expired, String orderStatus,
                         String contractStatus) {
    }

    /** Why {@code target} takes no merge ask now; null when it takes one. The address is compared by {@link #address}. */
    public static String refusal(Target target) {
        if (target.supplement()) {
            return SUPPLEMENT;
        }
        if (target.legacy()) {
            return LEGACY;
        }
        return switch (target.status()) {
            case DRAFT, CHANGES_REQUESTED -> null;
            case SENT -> target.expired() ? EXPIRED : null;
            case ACCEPTED -> ACCEPTED_CONVERT_FIRST;
            case CONVERTED -> converted(target.orderStatus(), target.contractStatus());
            case EXPIRED -> EXPIRED;
            default -> CANCELLED;
        };
    }

    private static String converted(String orderStatus, String contractStatus) {
        if ("CANCELLED".equals(orderStatus)) {
            return ORDER_CANCELLED;
        }
        if ("CUSTOMER_SIGNED".equals(contractStatus)) {
            return CUSTOMER_SIGNED;
        }
        if (contractStatus != null && !UNSIGNED_CONTRACTS.contains(contractStatus)) {
            return SIGNED;
        }
        return orderStatus != null && AMENDABLE_ORDERS.contains(orderStatus) ? null : ORDER_NOT_DRAFT;
    }

    /**
     * The address rule (§4.2): a quote with no address yet takes an ask of any address - merging snapshots the ask's -
     * and one with an address takes an ask of that address only. {@code askedKey} is the request's key: the address, or
     * the zero UUID when it named none, which then matches a quote with none only.
     *
     * @return {@link #OTHER_ADDRESS}, or null when they agree
     */
    public static String address(UUID quoteAddressId, UUID askedKey) {
        return quoteAddressId == null || quoteAddressId.equals(askedKey) ? null : OTHER_ADDRESS;
    }
}
