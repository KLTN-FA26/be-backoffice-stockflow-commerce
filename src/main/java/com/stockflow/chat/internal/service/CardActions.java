package com.stockflow.chat.internal.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.stockflow.chat.internal.domain.CardKind;
import com.stockflow.chat.internal.domain.CardState;

import java.util.List;

/**
 * The actions a card offers, and to which side (kltn-docs 16 §3 Output, BR-03, BR-10, BR-11). Worked out from the card's
 * kind, its state and the document's status in its payload whenever a card is shown, so a client draws exactly the
 * buttons the server will accept - and never a button on a card that is no longer open.
 *
 * <ul>
 *   <li>QUOTE_REQUEST: Sales {@code CONFIRM_REQUEST}, only on a project's request, only once every design on it is
 *       approved (BR-11), not while a merge ask on it is pending (G7) and not once a pricing request was confirmed
 *       from it. The back office turns it into its confirm screen ({@code ?quoteRequestId=}); the server takes no
 *       action on it (quote rework 18/12, HOP-DONG-API §6.9);</li>
 *   <li>QUOTE: the customer {@code ACCEPT} (cartons per line) or {@code REQUEST_CHANGES} (feedback), while sent;</li>
 *   <li>SAMPLE_APPROVAL: the customer {@code APPROVE} or {@code REQUEST_REPRINT} (note required), while the round
 *       waits - never Sales (BR-10);</li>
 *   <li>CSAT_SURVEY: the customer {@code RATE} (1-5, comment);</li>
 *   <li>CONTRACT, PAYMENT_INFO, PAYMENT_REMINDER, INVOICE, ORDER_STATUS: none - they show, link and pay by transfer.</li>
 * </ul>
 */
public final class CardActions {

    /** Sales: open the back office's confirm screen for a quote request - navigation only, never a server act. */
    public static final String CONFIRM_REQUEST = "CONFIRM_REQUEST";
    /**
     * The action a quote request's card is logged as answered by when a quote is drawn from it (its history keeps the
     * name the card's own button had before the quote rework); never offered.
     */
    public static final String CREATE_QUOTE = "CREATE_QUOTE";
    /** The action a quote request's card is logged as answered by when a pricing request is confirmed from it. */
    public static final String REQUEST_CONFIRMED = "REQUEST_CONFIRMED";
    public static final String ACCEPT = "ACCEPT";
    public static final String REQUEST_CHANGES = "REQUEST_CHANGES";
    public static final String APPROVE = "APPROVE";
    public static final String REQUEST_REPRINT = "REQUEST_REPRINT";
    public static final String RATE = "RATE";

    /** What each side may do on a card now. */
    public record Available(List<String> customer, List<String> staff) {
        static final Available NONE = new Available(List.of(), List.of());
    }

    private CardActions() {
    }

    public static Available of(CardKind kind, CardState state, JsonNode payload) {
        if (state != CardState.OPEN || payload == null) {
            return Available.NONE;
        }
        return switch (kind) {
            case QUOTE_REQUEST -> quotable(payload) ? new Available(List.of(), List.of(CONFIRM_REQUEST)) : Available.NONE;
            case QUOTE -> "SENT".equals(payload.path("status").asText())
                    ? new Available(List.of(ACCEPT, REQUEST_CHANGES), List.of()) : Available.NONE;
            case SAMPLE_APPROVAL -> "WAITING".equals(payload.path("status").asText())
                    ? new Available(List.of(APPROVE, REQUEST_REPRINT), List.of()) : Available.NONE;
            case CSAT_SURVEY -> new Available(List.of(RATE), List.of());
            default -> Available.NONE;
        };
    }

    /**
     * Whether a quote request's card may be quoted: it is a project's request (a quote is no longer asked on a single
     * design, so an older card of such a request offers nothing), the request is open, and every design on it approved
     * with the customer's own SKU issued (BR-11; 14 BR-22). Not while the customer's ask to merge its designs into a
     * quote is PENDING (flow audit 2026-12-03 §4; round 3, G7): Sales answer the ask - absorb or decline - first, and a
     * separate quote drawn up meanwhile would quote the same designs twice.
     */
    static boolean quotable(JsonNode payload) {
        if (payload.hasNonNull("quoteId") || payload.hasNonNull("pricingRequestId")) {
            return false;
        }
        if ("PENDING".equals(payload.path("merge").path("state").asText())) {
            return false;
        }
        if (!"PROJECT".equals(payload.path("scope").asText()) || !"OPEN".equals(payload.path("status").asText())) {
            return false;
        }
        JsonNode lines = payload.path("lines");
        if (!lines.isArray() || lines.isEmpty()) {
            return false;
        }
        for (JsonNode line : lines) {
            if (!approved(line)) {
                return false;
            }
        }
        return true;
    }

    private static boolean approved(JsonNode design) {
        return "APPROVED".equals(design.path("designStatus").asText()) && design.hasNonNull("customerSku")
                && !design.path("customerSku").asText().isBlank();
    }
}
