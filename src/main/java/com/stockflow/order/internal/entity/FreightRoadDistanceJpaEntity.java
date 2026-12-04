package com.stockflow.order.internal.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * {@code ordering.freight_road_distance} (V20270303000300; pricing plan 2026-12-03 section 2.2): one road distance Goong
 * answered for a point pair, kept so the pair is never asked twice. Read-only here: rows are written by
 * {@code FreightRoadDistanceJpaRepository.keep}, an insert that leaves a pair already kept alone.
 */
@Entity
@Table(name = "freight_road_distance", schema = "ordering")
public class FreightRoadDistanceJpaEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;
    @Column(name = "origin_latitude", nullable = false, updatable = false, precision = 9, scale = 6)
    private BigDecimal originLatitude;
    @Column(name = "origin_longitude", nullable = false, updatable = false, precision = 9, scale = 6)
    private BigDecimal originLongitude;
    @Column(name = "destination_latitude", nullable = false, updatable = false, precision = 9, scale = 6)
    private BigDecimal destinationLatitude;
    @Column(name = "destination_longitude", nullable = false, updatable = false, precision = 9, scale = 6)
    private BigDecimal destinationLongitude;
    @Column(name = "distance_m", nullable = false, updatable = false) private int distanceM;
    @Column(name = "source", nullable = false, updatable = false, length = 16) private String source;
    @Column(name = "fetched_at", nullable = false, updatable = false) private Instant fetchedAt;

    protected FreightRoadDistanceJpaEntity() {
    }

    public UUID getId() { return id; }
    public int getDistanceM() { return distanceM; }
    public String getSource() { return source; }
    public Instant getFetchedAt() { return fetchedAt; }
}
