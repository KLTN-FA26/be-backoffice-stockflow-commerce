package com.stockflow.design.internal.controller.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * A design project in its owner's list: what it is, and how many designs it holds, archived ones aside. {@code isDefault}
 * marks the customer's default project, where a design started without one goes (kltn-docs 12 BR-23.2).
 * {@code approvedCount}: how many of its designs are approved - the quote request picker's "x approved" (flow audit
 * 2026-12-03 §3.4).
 */
public record DesignProjectSummaryResponse(UUID id, String name, String description, String status, long version,
                                           long designCount, Instant createdAt, Instant archivedAt,
                                           boolean isDefault, long approvedCount) {
}
