package com.stockflow.notification.api;

import java.time.Instant;
import java.util.UUID;

/**
 * One attempt at a message to a partner (a production order's producer), as the back office shows it.
 *
 * @param templateCode  the message's template ({@code production_order_sent}, ...)
 * @param mailType      the stable kind of message, read from what the message is - {@code SENT},
 *                      {@code SAMPLE_APPROVED} or {@code STOPPED} - so a screen never guesses it from a template or a
 *                      text; null for a message of no known kind
 * @param nextAttemptAt when the system tries this message again; null when no retry is scheduled (sent, skipped, given
 *                      up, or a failure that is final)
 * @param gaveUp        true when the attempt failed and no further attempt will be made by the system: the last allowed
 *                      attempt, or a refusal that can never succeed. A message closed unsent because the order stopped
 *                      is not given up. Staff may still send it again by hand
 */
public record DeliveryAttemptSummary(
        UUID id,
        String channel,
        String status,
        Instant attemptedAt,
        Instant sentAt,
        String failure,
        int generation,
        int attemptNumber,
        String recipient,
        String templateCode,
        String mailType,
        Instant nextAttemptAt,
        boolean gaveUp) {}
