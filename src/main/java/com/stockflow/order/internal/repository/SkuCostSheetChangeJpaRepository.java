package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.SkuCostSheetChangeJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

/** The life of a SKU's cost sheets (ADR-0021): append-only, read newest first. */
public interface SkuCostSheetChangeJpaRepository extends JpaRepository<SkuCostSheetChangeJpaEntity, UUID> {

    /** What happened to one sheet, newest first. */
    @Query("select c from SkuCostSheetChangeJpaEntity c where c.costSheetId = :costSheetId "
            + "order by c.changedAt desc, c.id desc")
    List<SkuCostSheetChangeJpaEntity> findBySheet(@Param("costSheetId") UUID costSheetId);
}
