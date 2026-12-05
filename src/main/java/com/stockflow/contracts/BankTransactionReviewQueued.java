package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/** The queue-entry moment distinguishes a later return to review while keeping replays idempotent. */
public record BankTransactionReviewQueued(UUID transactionId, Instant queuedAt) {
}
