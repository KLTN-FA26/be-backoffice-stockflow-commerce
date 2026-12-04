package com.stockflow.assistant.internal.service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

/**
 * The back-office paths the work features link to (contract §0 rule 4: every item links to its screen, so the user
 * checks the source in one click). One place, so the routes are checked against the front end's list (its develop
 * branch's {@code /admin/...} pages) in one file. Where no page shows the thing, there is no link: a method answers
 * a list page with a filter, or the caller gives null, never a route made up.
 *
 * <p>Ids, codes and the lists' fixed status labels only: a path never carries a name or anything someone typed.</p>
 */
final class WorkLinks {

    /** The dashboard, which shows the work queue itself. */
    static final String DASHBOARD = "/admin";

    /**
     * The order list reads {@code ?status=} as the front end's own labels, not the wire codes: its URL parser accepts
     * only the values of the FE's {@code ORDER_STATUSES} ("On Hold", ...) and drops anything else, so a code here
     * would open the list unfiltered. Only the statuses a link is built for are listed: another one throws where the
     * link is built (the work queue's definitions, at class initialisation) rather than filter nothing silently.
     */
    private static final Map<String, String> ORDER_STATUS_LABELS = Map.of(
            "ON_HOLD", "On Hold",
            "PENDING_PAYMENT", "Pending Payment",
            "AWAITING_STOCK", "Awaiting Stock");

    /** The goods receipt list reads {@code ?status=} as the FE's labels too ({@code RECEIPT_STATUSES}). */
    private static final Map<String, String> RECEIPT_STATUS_LABELS = Map.of("IN_PUTAWAY", "In Putaway");

    private WorkLinks() {
    }

    static String ordersList() {
        return "/admin/orders";
    }

    /** @param status the order's wire status ({@code ON_HOLD}, ...), written on the link as the list's label */
    static String orders(String status) {
        return "/admin/orders?status=" + queryValue(label(ORDER_STATUS_LABELS, status));
    }

    static String order(UUID orderId) {
        return "/admin/orders/" + orderId;
    }

    static String creditReviews() {
        return "/admin/orders/credit-holds";
    }

    static String quotesAwaitingPriceApproval() {
        return "/admin/quotes?priceReview=PENDING";
    }

    static String quote(UUID quoteId) {
        return "/admin/quotes/" + quoteId;
    }

    /**
     * No warehouse on the link: the receipt list reads no warehouse parameter, and the list is already read under the
     * user's own data scope, so a warehouse-bound user sees their warehouses' receipts only.
     *
     * @param status the receipt's wire status ({@code IN_PUTAWAY}), written on the link as the list's label
     */
    static String goodsReceipts(String status) {
        return "/admin/receipts?status=" + queryValue(label(RECEIPT_STATUS_LABELS, status));
    }

    static String goodsReceipt(UUID receiptId) {
        return "/admin/receipts/" + receiptId;
    }

    static String returnReceipt(UUID receiptId) {
        return "/admin/receipts/returns/" + receiptId;
    }

    static String pendingAdjustments() {
        return "/admin/inventory/adjustments?status=PENDING_APPROVAL";
    }

    static String adjustment(UUID adjustmentId) {
        return "/admin/inventory/adjustments/" + adjustmentId;
    }

    static String bankTransactionsToReview() {
        return "/admin/payment/bank-transactions?status=NEEDS_REVIEW";
    }

    static String bankTransaction(UUID transactionId) {
        return "/admin/payment/bank-transactions/" + transactionId;
    }

    static String overdueInstallments() {
        return "/admin/payment/installments?overdue=true";
    }

    static String installment(UUID installmentId) {
        return "/admin/payment/installments/" + installmentId;
    }

    static String productionOrder(UUID productionOrderId) {
        return "/admin/production-orders/" + productionOrderId;
    }

    /**
     * The whole e-invoice list, no status: the list (and {@code GET /einvoices} behind it) filters by one status only,
     * so no link can ask for DRAFT, SUBMITTING and REJECTED together; it already lists those still to issue first,
     * nearest deadline first; and narrowing to DRAFT would hide the REJECTED ones, the invoices that need fixing.
     */
    static String einvoicesToIssue() {
        return "/admin/invoicing/einvoices";
    }

    /** The carton list searched by the LPN: there is no page of one carton. */
    static String carton(String lpn) {
        return "/admin/inventory/cartons?q=" + URLEncoder.encode(lpn, StandardCharsets.UTF_8);
    }

    static String pickTask(UUID taskId) {
        return "/admin/picking/" + taskId;
    }

    /** A carton check is worked on its pick task's packing page. */
    static String cartonCheck(UUID taskId) {
        return "/admin/packing/" + taskId;
    }

    static String putawayTask(UUID taskId) {
        return "/admin/putaway/" + taskId;
    }

    static String cycleCount(UUID countId) {
        return "/admin/inventory/cycle-counts/" + countId;
    }

    private static String label(Map<String, String> labels, String status) {
        String label = labels.get(status);
        if (label == null) {
            throw new IllegalArgumentException("No list label for status " + status);
        }
        return label;
    }

    /** A query value with its spaces as {@code %20}: unambiguous to every reader, unlike the form encoding's "+". */
    private static String queryValue(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
