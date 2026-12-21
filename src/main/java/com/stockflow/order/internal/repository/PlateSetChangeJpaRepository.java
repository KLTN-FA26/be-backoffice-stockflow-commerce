package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.PlateSetChangeJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

/** A plate set's history: append-only, read newest first. */
public interface PlateSetChangeJpaRepository extends JpaRepository<PlateSetChangeJpaEntity, UUID> {

    @Query("select c from PlateSetChangeJpaEntity c where c.plateSetId = :plateSetId "
            + "order by c.changedAt desc, c.id desc")
    List<PlateSetChangeJpaEntity> findBySet(@Param("plateSetId") UUID plateSetId);
}
