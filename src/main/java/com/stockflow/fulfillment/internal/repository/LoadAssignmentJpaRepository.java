package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.LoadAssignmentJpaEntity;

import java.util.List;
import java.util.UUID;

/** The assignments and unassignments of each trip (09 BR-49, XR-2), append-only. */
public interface LoadAssignmentJpaRepository extends BaseJpaRepository<LoadAssignmentJpaEntity> {

    /** The trip's history, newest first ({@code ix_load_assignment_load}). */
    List<LoadAssignmentJpaEntity> findByLoadIdOrderByActedAtDescIdDesc(UUID loadId);
}
