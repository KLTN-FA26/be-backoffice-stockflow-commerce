package com.stockflow.design.api;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * Which approved designs revise which (ADR-0021; KE-HOACH 3.11.4b, BR-Q31): a design drawn as a change of an approved
 * one keeps the snapshot it was drawn from ({@code design_draft.parent_snapshot_id}), and its own approved snapshot is
 * then a revision of that one. Read-only; a fact of the design, never a judgement of whether anything can be reused -
 * the pricing request's "revision of &lt;SKU&gt;" mark and the "compared with the previous version" block read it.
 */
public interface DesignRevisions {

    /**
     * The parent snapshot of each of {@code snapshotIds}, by snapshot id: the snapshot its design was drawn from. In one
     * read whatever the count; a snapshot that revises nothing, or an unknown id, is absent; empty in, empty out.
     */
    Map<UUID, UUID> parentsOf(Collection<UUID> snapshotIds);
}
