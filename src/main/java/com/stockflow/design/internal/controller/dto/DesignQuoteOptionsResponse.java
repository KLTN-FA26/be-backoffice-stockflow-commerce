package com.stockflow.design.internal.controller.dto;

import java.util.List;
import java.util.UUID;

/**
 * What the customer may ask a quote for now, and where (flow audit 2026-12-03 §3.4): the FE shows only the choices
 * that hold. {@code deliveryAddress} is the address asked about - the one named, else the default SHIPPING one; its
 * {@code id} null when the customer has none. {@code openRequest}, the open request of that address, null when none.
 * {@code deals}, the project's quotes in progress and orders not signed yet. {@code designs}, its approved designs and
 * where each is already asked or quoted. A deal with {@code mergeable} takes a merge ask (§4).
 */
public record DesignQuoteOptionsResponse(Project project, Address deliveryAddress,
                                         DesignProjectQuoteRequestResponse openRequest, List<Deal> deals,
                                         List<Design> designs) {

    public record Project(UUID id, String name, String status) {
    }

    public record Address(UUID id, String label) {
    }

    /**
     * @param kind               QUOTE, or SUPPLEMENT for an order whose contract nobody signed yet
     * @param quoteId            a QUOTE deal's quote; a SUPPLEMENT deal's open supplementary quote, null while the
     *                           order has none (Sales open one when they merge)
     * @param quoteNumber        null for a quote never sent: Sales' working copy; the order's number for SUPPLEMENT
     * @param quoteVersion       the version a merge ask sends: the base quote's for a SUPPLEMENT deal
     * @param mergeable          whether a merge ask into this deal is taken from the address asked about
     * @param notMergeableReason why not ({@code EXPIRED}, {@code ACCEPTED_CONVERT_FIRST}, {@code CUSTOMER_SIGNED},
     *                           {@code SIGNED}, {@code ORDER_NOT_DRAFT}, {@code OTHER_ADDRESS}, ...); null when it is
     * @param pendingMergeAsk    the request id of the merge ask already waiting on it; a new ask folds into it
     * @param baseQuoteId        a SUPPLEMENT deal's base quote, the quote the order was placed from; null for QUOTE. A
     *                           merge ask may name either {@code quoteId} or {@code baseQuoteId}
     * @param supplementNumber   a SUPPLEMENT deal's supplementary quote number, once it was sent; null before
     */
    public record Deal(String kind, UUID quoteId, String quoteNumber, long quoteVersion, String status,
                       String orderNumber, String contractStatus, UUID deliveryAddressId,
                       String deliveryAddressLabel, boolean mergeable, String notMergeableReason,
                       UUID pendingMergeAsk, UUID baseQuoteId, String supplementNumber) {
    }

    public record Design(UUID designId, String name, String customerSku, String status,
                         List<DesignProjectQuoteRequestResponse.AlreadyOn> alreadyOn) {
    }
}
