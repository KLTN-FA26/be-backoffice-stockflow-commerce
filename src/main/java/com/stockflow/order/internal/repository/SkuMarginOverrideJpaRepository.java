package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.order.internal.entity.SkuMarginOverrideJpaEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The SKU bands of layer (c) (ADR-0021), read with their pairs per break in one statement. */
public interface SkuMarginOverrideJpaRepository extends BaseJpaRepository<SkuMarginOverrideJpaEntity> {

    /** The bands of {@code costSheetIds} with their pairs per break. */
    @Query("select distinct o from SkuMarginOverrideJpaEntity o left join fetch o.breaks "
            + "where o.costSheetId in :costSheetIds")
    List<SkuMarginOverrideJpaEntity> findBySheetsWithBreaks(@Param("costSheetIds") Collection<UUID> costSheetIds);

    /** One band with its pairs per break. */
    @Query("select distinct o from SkuMarginOverrideJpaEntity o left join fetch o.breaks where o.id = :id")
    Optional<SkuMarginOverrideJpaEntity> findWithBreaks(@Param("id") UUID id);

    /** The band of a sheet under {@code FOR UPDATE}, after the sheet's own lock (KE-HOACH 5.2). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from SkuMarginOverrideJpaEntity o where o.costSheetId = :costSheetId")
    Optional<SkuMarginOverrideJpaEntity> findBySheetForUpdate(@Param("costSheetId") UUID costSheetId);
}
