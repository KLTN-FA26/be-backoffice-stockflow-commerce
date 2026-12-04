package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.FreightOriginChangeJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The log of departure points set (pricing round 2 item 9; set once since V20270315000100): appended to, read newest
 * first.
 */
public interface FreightOriginChangeJpaRepository extends JpaRepository<FreightOriginChangeJpaEntity, UUID> {

    @Modifying
    @Query(value = """
            INSERT INTO ordering.freight_origin_change (id, warehouse_id, address_before, latitude_before,
                                                        longitude_before, address_after, latitude_after,
                                                        longitude_after, changed_by, changed_at)
            VALUES (:id, :warehouseId, :addressBefore, :latitudeBefore, :longitudeBefore, :addressAfter,
                    :latitudeAfter, :longitudeAfter, :changedBy, :changedAt)""", nativeQuery = true)
    int keep(@Param("id") UUID id, @Param("warehouseId") UUID warehouseId,
             @Param("addressBefore") String addressBefore, @Param("latitudeBefore") BigDecimal latitudeBefore,
             @Param("longitudeBefore") BigDecimal longitudeBefore, @Param("addressAfter") String addressAfter,
             @Param("latitudeAfter") BigDecimal latitudeAfter, @Param("longitudeAfter") BigDecimal longitudeAfter,
             @Param("changedBy") UUID changedBy, @Param("changedAt") Instant changedAt);

    @Query(value = "SELECT * FROM ordering.freight_origin_change ORDER BY changed_at DESC, id DESC LIMIT :limit",
            nativeQuery = true)
    List<FreightOriginChangeJpaEntity> newest(@Param("limit") int limit);
}
