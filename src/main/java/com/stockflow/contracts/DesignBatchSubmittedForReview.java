package com.stockflow.contracts;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Published by the <b>design</b> module when a customer submits one or more drafts of a design project and every one
 * passes the preflight (kltn-docs 12 §4.10, BR-19) - the only way a design is submitted (owner decision 2026-12-01):
 * one review round, waiting for Sales first (design-3d-print plan §11; the coordinator hears of it when Sales forward
 * the designs, {@link DesignsForwardedForReview}). {@code notification} tells the customer's salesperson - the Sales
 * Managers when it has none - once for the round, {@code chat} moves the quote cards of the designs in it. Facts only.
 *
 * @param roundId     the review round
 * @param projectId   the project the designs are in
 * @param customerId  whose designs they are
 * @param designIds   the designs now waiting for Sales together
 * @param submittedAt when they were submitted
 */
public record DesignBatchSubmittedForReview(UUID roundId, UUID projectId, UUID customerId, List<UUID> designIds,
                                            Instant submittedAt) {

    public DesignBatchSubmittedForReview {
        designIds = List.copyOf(designIds);
    }
}
