package com.stockflow.design.internal.repository;

import com.stockflow.design.internal.entity.DesignDecisionIssueJpaEntity;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Spring Data repository for {@link DesignDecisionIssueJpaEntity}. A plain {@link JpaRepository}: the row has a
 * composite key and no version, so {@code BaseJpaRepository}'s specifications have nothing to scope.
 */
public interface DesignDecisionIssueJpaRepository
        extends JpaRepository<DesignDecisionIssueJpaEntity, DesignDecisionIssueJpaEntity.Key> {

    /** The issues of several returns, each in display order: what a design's history shows beside its decisions. */
    List<DesignDecisionIssueJpaEntity> findByDecisionIdInOrderByDecisionIdAscPositionAsc(Collection<UUID> decisionIds);
}
