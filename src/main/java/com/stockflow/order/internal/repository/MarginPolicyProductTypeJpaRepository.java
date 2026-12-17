package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.order.internal.entity.MarginPolicyProductTypeJpaEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

/** The markup pairs of the print product types, layer (b) (ADR-0021). */
public interface MarginPolicyProductTypeJpaRepository extends BaseJpaRepository<MarginPolicyProductTypeJpaEntity> {

    /** The type's pair under {@code FOR UPDATE}: the first read of its change (KE-HOACH 5.2). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from MarginPolicyProductTypeJpaEntity p where p.printProductTypeId = :typeId")
    Optional<MarginPolicyProductTypeJpaEntity> findByTypeForUpdate(@Param("typeId") UUID typeId);
}
