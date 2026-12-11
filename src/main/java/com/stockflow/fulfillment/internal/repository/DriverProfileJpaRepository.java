package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.DriverProfileJpaEntity;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** The driver profiles by warehouse (kltn-docs 09 BR-48). */
public interface DriverProfileJpaRepository extends BaseJpaRepository<DriverProfileJpaEntity> {

    Optional<DriverProfileJpaEntity> findByUserId(UUID userId);

    /** Which of {@code userIds} already have a profile (one each, {@code uk_driver_profile_user}). */
    @Query("select p.userId from DriverProfileJpaEntity p where p.userId in :userIds")
    List<UUID> userIdsAmong(@Param("userIds") Collection<UUID> userIds);

    /** The accounts that have a profile at one of {@code warehouseIds}: what a search by name looks through. */
    @Query("select p.userId from DriverProfileJpaEntity p where p.warehouseId in :warehouseIds")
    List<UUID> userIdsAt(@Param("warehouseIds") Collection<UUID> warehouseIds);

    /** The accounts that have a profile, at any warehouse. */
    @Query("select p.userId from DriverProfileJpaEntity p")
    List<UUID> allUserIds();

    /** The profiles of a warehouse in a status, e.g. the ACTIVE drivers a load may be given. */
    List<DriverProfileJpaEntity> findByWarehouseIdAndStatus(UUID warehouseId, String status);
}
