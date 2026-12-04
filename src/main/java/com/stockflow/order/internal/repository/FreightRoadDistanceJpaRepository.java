package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.FreightRoadDistanceJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * The road distances Goong answered, per point pair (pricing plan 2026-12-03 section 2.2: asked once, kept). Points are
 * compared at the scale they are kept, six decimals ({@code GeoPoint.SCALE}), so a pair read back is the pair written.
 */
public interface FreightRoadDistanceJpaRepository extends JpaRepository<FreightRoadDistanceJpaEntity, UUID> {

    @Query("""
            select d from FreightRoadDistanceJpaEntity d
             where d.originLatitude = :originLatitude and d.originLongitude = :originLongitude
               and d.destinationLatitude = :destinationLatitude and d.destinationLongitude = :destinationLongitude""")
    Optional<FreightRoadDistanceJpaEntity> findPair(@Param("originLatitude") BigDecimal originLatitude,
                                                    @Param("originLongitude") BigDecimal originLongitude,
                                                    @Param("destinationLatitude") BigDecimal destinationLatitude,
                                                    @Param("destinationLongitude") BigDecimal destinationLongitude);

    /**
     * Keeps a distance; a pair already kept - by a colleague asking the same pair at the same moment - is left as it is,
     * so two first askers never fail each other ({@code uk_freight_road_distance_pair}).
     */
    @Modifying
    @Query(value = """
            INSERT INTO ordering.freight_road_distance (id, origin_latitude, origin_longitude, destination_latitude,
                                                        destination_longitude, distance_m, source, fetched_at)
            VALUES (:id, :originLatitude, :originLongitude, :destinationLatitude, :destinationLongitude, :distanceM,
                    'GOONG', :fetchedAt)
            ON CONFLICT (origin_latitude, origin_longitude, destination_latitude, destination_longitude) DO NOTHING""",
            nativeQuery = true)
    int keep(@Param("id") UUID id, @Param("originLatitude") BigDecimal originLatitude,
             @Param("originLongitude") BigDecimal originLongitude,
             @Param("destinationLatitude") BigDecimal destinationLatitude,
             @Param("destinationLongitude") BigDecimal destinationLongitude, @Param("distanceM") int distanceM,
             @Param("fetchedAt") Instant fetchedAt);
}
