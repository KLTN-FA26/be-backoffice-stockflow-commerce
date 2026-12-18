package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.order.internal.entity.PricingRequestJpaEntity;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

/** The pricing requests (V20270421000100). Their lines are read with them ({@link #findWithLines}). */
public interface PricingRequestJpaRepository extends BaseJpaRepository<PricingRequestJpaEntity> {

    /** One request with its lines, in one statement. */
    @Query("select distinct r from PricingRequestJpaEntity r left join fetch r.lines where r.id = :id")
    Optional<PricingRequestJpaEntity> findWithLines(@Param("id") UUID id);

    /** The next running part of a request number; gaps are the price of a rolled-back creation. */
    @Query(value = "SELECT nextval('ordering.pricing_request_number_seq')", nativeQuery = true)
    long nextNumberSequence();
}
