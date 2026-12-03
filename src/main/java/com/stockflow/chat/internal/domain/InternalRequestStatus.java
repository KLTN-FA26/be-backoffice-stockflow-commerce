package com.stockflow.chat.internal.domain;

/**
 * Where an internal question stands (CHAT-HOP-DONG D4): {@code OPEN -> ANSWERED | WITHDRAWN}. Mapped
 * {@code EnumType.STRING}; {@code ck_internal_request_status} holds the same list.
 */
public enum InternalRequestStatus {
    /** Waiting for the person asked. */
    OPEN,
    /** The person asked answered; the answer is an internal note of the conversation too. */
    ANSWERED,
    /** Nobody needs the answer any more. */
    WITHDRAWN
}
