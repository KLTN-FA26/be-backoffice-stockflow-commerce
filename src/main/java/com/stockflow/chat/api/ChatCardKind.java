package com.stockflow.chat.api;

/**
 * The cards the system puts into a conversation (kltn-docs 16 §3 Output). Same names as the chat's own, every one of
 * them: the transcript and a posted card map one onto the other by name, so a kind missing here would fail a
 * transcript holding such a card. Each kind's payload shape is agreed between the module that sends it and the
 * clients that draw it. The after-sales kinds are CHAT-HOP-DONG D11's.
 */
public enum ChatCardKind {
    QUOTE_REQUEST, QUOTE, CONTRACT, PAYMENT_INFO, PAYMENT_REMINDER, SAMPLE_APPROVAL, INVOICE, ORDER_STATUS,
    PRODUCTION_PROGRESS, CSAT_SURVEY, CANCELLATION_REQUEST, RETURN_REQUEST, DELIVERY_FAILURE,
    DELIVERY_SHORTFALL
}
