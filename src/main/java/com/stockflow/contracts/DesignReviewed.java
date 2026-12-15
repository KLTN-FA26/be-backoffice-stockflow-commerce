package com.stockflow.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by the <b>design</b> module when a customer's design is decided (kltn-docs 12 §4.4, §4.5): approved or
 * returned by the Production Coordinator, or returned by Sales before them (design-3d-print plan §11.2 rule 2) - to the
 * customer a return is a return, whoever made it. {@code notification} tells the customer. The sales staff are not told per design: a quote is asked only over a
 * design project, and they hear of it through {@link DesignProjectQuoteRequested} and, once every design on the request
 * is approved, {@link DesignProjectQuoteRequestReady} (owner decision 2026-12-01). Facts only - the reason a design was
 * returned stays in the design's own history, where the customer reads it.
 *
 * @param designId    the design decided
 * @param ownerUserId the customer's own login that owns it
 * @param outcome     {@code APPROVED} or {@code RETURNED}
 * @param sku         the customer's SKU issued for it when approved; the variant it is drawn on when returned
 * @param decidedAt   when it was decided
 */
public record DesignReviewed(UUID designId, UUID ownerUserId, String outcome, String sku, Instant decidedAt) {
}
