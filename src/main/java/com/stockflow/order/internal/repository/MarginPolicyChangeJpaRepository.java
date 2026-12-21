package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.MarginPolicyChangeJpaEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.UUID;

/** The history of the margin policy (ADR-0021, BR-Q07): append-only, read newest first. */
public interface MarginPolicyChangeJpaRepository extends JpaRepository<MarginPolicyChangeJpaEntity, UUID> {

    /** The changes of {@code layer} (null: every layer) between {@code from} and {@code to} (null: open). */
    @Query("select c from MarginPolicyChangeJpaEntity c where (:layer is null or c.layer = :layer) "
            + "and (cast(:from as timestamp) is null or c.changedAt >= :from) "
            + "and (cast(:to as timestamp) is null or c.changedAt < :to) "
            + "order by c.changedAt desc, c.id desc")
    Page<MarginPolicyChangeJpaEntity> search(@Param("layer") String layer, @Param("from") Instant from,
                                             @Param("to") Instant to, Pageable pageable);

    /** The changes of one cost sheet's band, newest first: the band's part of the sheet's history. */
    @Query("select c from MarginPolicyChangeJpaEntity c where c.costSheetId = :costSheetId "
            + "order by c.changedAt desc, c.id desc")
    java.util.List<MarginPolicyChangeJpaEntity> findBySheet(@Param("costSheetId") UUID costSheetId);
}
