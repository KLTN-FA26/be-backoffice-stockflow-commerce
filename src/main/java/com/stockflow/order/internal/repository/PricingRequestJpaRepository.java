package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.order.internal.entity.PricingRequestJpaEntity;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

/** The pricing requests (V20270421000210). Their lines are read with them ({@link #findWithLines}). */
public interface PricingRequestJpaRepository extends BaseJpaRepository<PricingRequestJpaEntity> {

    /** One request with its lines, in one statement. */
    @Query("select distinct r from PricingRequestJpaEntity r left join fetch r.lines where r.id = :id")
    Optional<PricingRequestJpaEntity> findWithLines(@Param("id") UUID id);

    /**
     * A transaction-scoped advisory lock on {@code key}: {@code pricing-request-create:<client key>} and
     * {@code pricing-request-source:<design request>} (THIET-KE-BE §3), so two presses of the same confirmation queue.
     */
    @Query(value = "SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))) AS locked",
            nativeQuery = true)
    Integer lockKey(@Param("key") String key);

    /** The requests {@code ids} with their lines, in one statement. */
    @Query("select distinct r from PricingRequestJpaEntity r left join fetch r.lines where r.id in :ids")
    java.util.List<PricingRequestJpaEntity> findAllWithLines(@Param("ids") java.util.Collection<UUID> ids);

    /** The next running part of a request number; gaps are the price of a rolled-back creation. */
    @Query(value = "SELECT nextval('ordering.pricing_request_number_seq')", nativeQuery = true)
    long nextNumberSequence();
}
