package com.stockflow.design.api;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * A customer's designs and design projects, read for a module that refers to them without owning them - the chat
 * (kltn-docs 16 §1: a conversation can be about a design or a design project of the customer). Read-only, one statement
 * per call; any status is answered, archived included: whether it may be talked about is the caller's question.
 */
public interface CustomerDesigns {

    Optional<CustomerDesign> design(UUID designId);

    Optional<CustomerDesign> project(UUID projectId);

    /**
     * Each of {@code projectIds}' projects, by id, in one statement: a page of quotes names its projects without a read
     * per row (flow audit 2026-12-03 §2.3). An unknown id is not a key.
     */
    java.util.Map<UUID, CustomerDesign> projects(java.util.Collection<UUID> projectIds);

    /** The customer's designs, the most recently changed first, at most {@code limit}. */
    List<CustomerDesign> recentDesigns(UUID customerId, int limit);

    /**
     * The customer's design projects whose name contains {@code q} (case ignored; all for a blank one), the most
     * recently changed first, at most {@code limit}: the chat's "attach a document" picker (CHAT-HOP-DONG D12.6).
     */
    List<CustomerDesign> recentProjects(UUID customerId, String q, int limit);
}
