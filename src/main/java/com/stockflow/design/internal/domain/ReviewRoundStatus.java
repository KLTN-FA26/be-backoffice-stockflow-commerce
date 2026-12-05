package com.stockflow.design.internal.domain;

/**
 * Where a project's review round stands, as the Production Coordinator's list filters it (kltn-docs 12 §4.10, BR-20).
 * Derived from {@code design_review_round.closed_at}, never stored: the list without a status shows both.
 *
 * <ul>
 *   <li>{@code WAITING} - at least one design of the round has no decision yet ({@code closed_at} is null);</li>
 *   <li>{@code DECIDED} - every design has been approved or returned, and the round is closed.</li>
 * </ul>
 */
public enum ReviewRoundStatus { WAITING, DECIDED }
