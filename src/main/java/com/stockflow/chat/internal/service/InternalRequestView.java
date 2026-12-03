package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.ContextKind;
import com.stockflow.chat.internal.domain.InternalRequest;
import com.stockflow.chat.internal.domain.InternalRequestStatus;

import java.time.Instant;
import java.util.UUID;

/**
 * An internal question as its two people see it (CHAT-HOP-DONG §3.4, D4): the question, who asked whom, the customer
 * (code and name) and the document it is about - never the conversation, which the person asked may not read (16 §2,
 * BR-16).
 *
 * @param context             the conversation's document the question is about; null when none
 * @param canAnswer           the caller is the person asked and it is open
 * @param canWithdraw         the caller asked it, or steers the conversation (its agent or a supervisor), and it is open
 * @param canOpenConversation the caller reads the conversation itself ({@code ChatAccess}): the page offers "Mở hội
 *                            thoại"
 */
public record InternalRequestView(UUID id, UUID conversationId, UUID customerId, String customerCode,
                                  String customerName, Context context, Person askedBy, Person assignee,
                                  String question, InternalRequestStatus status, Instant askedAt, String answer,
                                  Instant answeredAt, Instant withdrawnAt,
                                  InternalRequest.WithdrawReason withdrawnReason, boolean canAnswer,
                                  boolean canWithdraw, boolean canOpenConversation) {

    /** A staff member, by display name. */
    public record Person(UUID userId, String name) {
    }

    /** The document the question is about: its kind, id and number or name. */
    public record Context(ContextKind kind, UUID refId, String label) {
    }
}
