package com.stockflow.design.internal.domain;

/**
 * Lifecycle of a design (kltn-docs 12 §5.1). Mapped {@code EnumType.STRING}; {@code ck_design_draft_status} lists the
 * same five.
 *
 * <ul>
 *   <li>{@code DRAFT} - the customer is designing; only they see it (BR-03);</li>
 *   <li>{@code SALES_REVIEW} - submitted, waiting for Sales to forward it to the coordinator or return it (design-3d-print
 *       plan §11). Nothing writes it until the Sales step (task 2.14); a submission still goes to PENDING_REVIEW;</li>
 *   <li>{@code PENDING_REVIEW} - waits for the coordinator's decision, and the customer cannot change it meanwhile
 *       (BR-07). A design gets here by passing preflight; the staff workflow that also led here is gone, and the
 *       designs it left waiting are drafts again (V20261108001000);</li>
 *   <li>{@code APPROVED} - files, snapshot and the customer's SKU issued; final (BR-08);</li>
 *   <li>{@code ARCHIVED} - a draft the customer deleted (BR-16); final, and absent for everyone.</li>
 * </ul>
 */
public enum DesignStatus { DRAFT, SALES_REVIEW, PENDING_REVIEW, APPROVED, ARCHIVED }
