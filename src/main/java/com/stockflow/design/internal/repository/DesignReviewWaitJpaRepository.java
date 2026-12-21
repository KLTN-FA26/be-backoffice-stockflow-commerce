package com.stockflow.design.internal.repository;

import com.stockflow.design.internal.entity.DesignReviewRoundDesignJpaEntity;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * When Sales forwarded the designs that still wait for the coordinator (B4.1): read for the "since" of a quote
 * request's technical review step, once for every design of the requests read. Read only.
 */
public interface DesignReviewWaitJpaRepository
        extends Repository<DesignReviewRoundDesignJpaEntity, DesignReviewRoundDesignJpaEntity.Key> {

    /** {@code [draftId, salesDecidedAt]} of each of {@code draftIds} forwarded and not decided yet (one row at most). */
    @Query("select m.draftId, m.salesDecidedAt from DesignReviewRoundDesignJpaEntity m where m.draftId in :draftIds "
            + "and m.outcome is null and m.salesOutcome = 'FORWARDED'")
    List<Object[]> forwardedWaiting(@Param("draftIds") Collection<UUID> draftIds);
}
