package com.stockflow.fulfillment.internal.repository;

import com.stockflow.fulfillment.internal.entity.LoadPlanPreviewJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.UUID;

/**
 * Stored load plan previews (XEP-THU). Every delete is one statement, so none loads a megabyte of JSON to remove it;
 * each runs in its caller's transaction.
 */
public interface LoadPlanPreviewJpaRepository extends JpaRepository<LoadPlanPreviewJpaEntity, UUID> {

    /** The creator's own previews of one plan: a new preview replaces them (one live preview per plan and creator). */
    @Modifying
    @Query("delete from LoadPlanPreviewJpaEntity p where p.loadPlanId = :planId and p.createdBy = :by")
    int deleteOf(@Param("planId") UUID planId, @Param("by") UUID by);

    /** One preview, only if it is this plan's and this creator's: discarding someone else's is a no-op. */
    @Modifying
    @Query("delete from LoadPlanPreviewJpaEntity p where p.id = :id and p.loadPlanId = :planId and p.createdBy = :by")
    int deleteOwn(@Param("id") UUID id, @Param("planId") UUID planId, @Param("by") UUID by);

    /** What the purge job removes: previews whose time ran out. */
    @Modifying
    @Query("delete from LoadPlanPreviewJpaEntity p where p.expiresAt < :now")
    int deleteExpired(@Param("now") Instant now);
}
