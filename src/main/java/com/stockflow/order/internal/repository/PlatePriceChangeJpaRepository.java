package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.PlatePriceChangeJpaEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** The history of the plate price list: append-only, read newest first. */
public interface PlatePriceChangeJpaRepository extends JpaRepository<PlatePriceChangeJpaEntity, UUID> {

    @Query("select c from PlatePriceChangeJpaEntity c order by c.changedAt desc, c.id desc")
    Page<PlatePriceChangeJpaEntity> newestFirst(Pageable pageable);

    /** When a price of the method was last saved or removed; empty when none ever was. */
    @Query("select max(c.changedAt) from PlatePriceChangeJpaEntity c where c.methodCode = :methodCode")
    Optional<Instant> lastChangeOf(@Param("methodCode") String methodCode);
}
