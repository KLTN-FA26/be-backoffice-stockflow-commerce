package com.stockflow.design.api;

import java.time.Instant;
import java.util.UUID;

/**
 * The customer's commitment that they hold the rights to every image of an approved design (design-3d-print task 3.6),
 * as the review round the design was approved in recorded it: what the printer is handed beside the files, so the paper
 * says who vouched for the images and when, not only that someone did. A design approved before submissions recorded
 * the commitment (the demo's) has none: nobody is named who did not confirm.
 *
 * @param terms           the wording agreed to ({@code design_review_round.image_rights_terms}, e.g.
 *                        {@code IMAGE-RIGHTS/1})
 * @param confirmedBy     the account that submitted the round ({@code submitted_by})
 * @param confirmedByName that account's display name now, or null when it is gone
 * @param confirmedAt     when the round was submitted ({@code submitted_at})
 */
public record ImageRightsCommitment(String terms, UUID confirmedBy, String confirmedByName, Instant confirmedAt) {
}
