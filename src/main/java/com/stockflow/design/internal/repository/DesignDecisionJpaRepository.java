package com.stockflow.design.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.design.internal.entity.DesignDecisionJpaEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import java.util.UUID;

public interface DesignDecisionJpaRepository extends BaseJpaRepository<DesignDecisionJpaEntity> {
    Page<DesignDecisionJpaEntity> findByDraftIdOrderByCreatedAtDescIdDesc(UUID draftId, Pageable pageable);

    /** The returns of the designs - by Sales or the coordinator - each design's latest first. */
    @org.springframework.data.jpa.repository.Query("select d from DesignDecisionJpaEntity d where d.draftId in :draftIds "
            + "and d.decision in ('RETURNED', 'SALES_RETURNED') order by d.draftId, d.createdAt desc, d.id desc")
    java.util.List<DesignDecisionJpaEntity> returnsOf(
            @org.springframework.data.repository.query.Param("draftIds") java.util.Collection<UUID> draftIds);
}
