package com.stockflow.chat.internal.domain;

/**
 * The cards the system draws into a conversation from a document (kltn-docs 16 §3 Output, BR-06, BR-10, BR-11). Each
 * card's data is the message's jsonb payload, shaped by its kind; package 3 writes and acts on them. Mapped
 * {@code EnumType.STRING}; {@code ck_message_card_kind} holds the same list.
 */
public enum CardKind {
    /**
     * A quote request on the customer's design project (BR-11). Older cards of a request on a single design keep this
     * kind, closed: a quote is asked per project only now.
     */
    QUOTE_REQUEST,
    /** A quote the customer accepts or asks to change on the card (16 §4.3 step 7). */
    QUOTE,
    /** The sales contract of an order, with its instalment schedule (16 §4.3 step 8). */
    CONTRACT,
    /** Transfer details of a due instalment, with its VietQR (BR-06). */
    PAYMENT_INFO,
    /** A reminder of an instalment or receivable that is due or overdue (16 §4.4 step 10). */
    PAYMENT_REMINDER,
    /** A print sample round the customer approves or asks to reprint (BR-10). */
    SAMPLE_APPROVAL,
    /** An issued e-invoice, to view or download (16 §4.6 step 15). */
    INVOICE,
    /** Where an order stands (16 §4.6 step 15). */
    ORDER_STATUS,
    /** Where a production order stands (16 §4.5 step 14). */
    PRODUCTION_PROGRESS,
    /** The satisfaction survey sent when a conversation is resolved (16 §4.6 step 18). */
    CSAT_SURVEY,
    /**
     * A cancellation request of an order and how it was decided (CHAT-HOP-DONG D11.1): shown, never acted on in the
     * chat - the decision is the order module's (16 BR-03).
     */
    CANCELLATION_REQUEST,
    /** A return request and where it stands, from the request to the refund (D11.2). */
    RETURN_REQUEST,
    /** A delivery that failed and what Sales decided: deliver again or cancel the rest (D11.3). */
    DELIVERY_FAILURE,
    /**
     * P7b (17 §4.16): a delivery that left cartons missing - "Giao thiếu N thùng" - and how it is put right: delivered
     * again with the next batch or separately, or reduced off the order. Information for the customer: Sales choose and
     * carry it out (GT-43, 14/12/2026).
     */
    DELIVERY_SHORTFALL
}
