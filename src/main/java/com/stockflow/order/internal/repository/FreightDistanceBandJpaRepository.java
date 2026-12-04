package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.FreightDistanceBandJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** The bands of the shipping fee policy's versions, in band order. */
public interface FreightDistanceBandJpaRepository extends JpaRepository<FreightDistanceBandJpaEntity, UUID> {

    List<FreightDistanceBandJpaEntity> findByPolicyIdOrderByBandNo(UUID policyId);

    /** The bands of several versions at once, for a page of the change log (one query, not one per version). */
    List<FreightDistanceBandJpaEntity> findByPolicyIdInOrderByPolicyIdAscBandNoAsc(Collection<UUID> policyIds);
}
