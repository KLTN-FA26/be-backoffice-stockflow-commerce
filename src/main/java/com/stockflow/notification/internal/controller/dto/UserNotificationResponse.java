package com.stockflow.notification.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.UUID;

/**
 * One inbox message. {@code read} is {@code readAt != null}, for a client that only wants the flag.
 *
 * <p>{@code dedupeKey} is the key the poster made the notice once per recipient with; it is shown because it is the
 * only field that tells apart notices of one category about one subject (a quote expiring, expired, unanswered,
 * unanswered again). It carries nothing the recipient cannot already see: the ids in it are the subject's, which
 * {@code sourceId} and {@code link} already show, or the recipient's own (a lead assigned to them), plus a revision, a
 * step name, a date or an instant. A poster must keep it so: no other person's id and no secret in a key.</p>
 */
public record UserNotificationResponse(
        UUID id,
        @Schema(description = "A code of the module that posted it, e.g. ORDER_SHIPPING; group and pick icons by it")
        String category,
        @Schema(description = "INFO, WARN or CRITICAL")
        String severity,
        String title,
        String body,
        @Schema(description = "A route of the application to open, starting with '/'; null when there is none")
        String link,
        @Schema(description = "What the message is about, e.g. ORDER; null when there is none")
        String sourceType,
        String sourceId,
        @Schema(description = "What the notice is, stable per kind: segments joined by ':', the first naming the kind and"
                + " the rest the subject (ids already in sourceId or link) and the step, e.g."
                + " quote:<quoteId>:expiring:r<revision>, quote-unanswered:<quoteId>:r<revision>. Never null; tell"
                + " notices apart by its leading segments, never parse the ids out of it")
        String dedupeKey,
        Instant createdAt,
        Instant readAt,
        boolean read) {
}
