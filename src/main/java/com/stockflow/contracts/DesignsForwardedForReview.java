package com.stockflow.contracts;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Published by the <b>design</b> module when Sales forward designs of a review round to the Production Coordinator
 * (design-3d-print plan §11.2 rule 2): the designs now wait for the technical review. {@code notification} tells whoever
 * reviews designs, and the customer that their designs went on; {@code chat} moves the cards that show them. Facts only.
 *
 * @param roundId     the review round
 * @param projectId   the project the designs are in
 * @param customerId  whose designs they are
 * @param ownerUserId the customer's own login that owns the project, told that the designs went on
 * @param designIds   the designs forwarded by this step
 * @param forwardedBy the salesperson or Sales Manager who forwarded them
 * @param forwardedAt when
 */
public record DesignsForwardedForReview(UUID roundId, UUID projectId, UUID customerId, UUID ownerUserId,
                                        List<UUID> designIds, UUID forwardedBy, Instant forwardedAt) {

    public DesignsForwardedForReview {
        designIds = List.copyOf(designIds);
    }
}
