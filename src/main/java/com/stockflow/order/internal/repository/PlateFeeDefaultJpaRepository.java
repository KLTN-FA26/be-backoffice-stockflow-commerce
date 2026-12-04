package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.PlateFeeDefaultJpaEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The default plate fees (pricing plan 2026-12-03 section 3). The table is small - a row per product at most per number of
 * colours - so the screen reads it whole and a lookup reads the rows that could apply to one product.
 */
public interface PlateFeeDefaultJpaRepository extends JpaRepository<PlateFeeDefaultJpaEntity, UUID> {

    /** Every row: the defaults for every product first, then by product and colours. */
    @Query("select d from PlateFeeDefaultJpaEntity d order by d.productId nulls first, d.colourCount nulls first")
    List<PlateFeeDefaultJpaEntity> findAllOrdered();

    /** The rows that could apply to a SKU of {@code productId}: its own and those for every product. */
    @Query("select d from PlateFeeDefaultJpaEntity d where d.productId = :productId or d.productId is null")
    List<PlateFeeDefaultJpaEntity> findCandidates(@Param("productId") UUID productId);

    /** The rows for every product only, for a SKU whose product is not known. */
    @Query("select d from PlateFeeDefaultJpaEntity d where d.productId is null")
    List<PlateFeeDefaultJpaEntity> findForEveryProduct();

    /** The row under {@code SELECT ... FOR UPDATE}, so a change and its log row are judged against the row as it is. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from PlateFeeDefaultJpaEntity d where d.id = :id")
    Optional<PlateFeeDefaultJpaEntity> lockById(@Param("id") UUID id);
}
