package com.stockflow.order.internal.entity;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Embeddable;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * {@code ordering.pricing_request_route} with its lines {@code pricing_request_route_line} (V20270421000100): one
 * version of a pricing request's route. Append-only ({@code tg_pricing_request_route_append_only}): persisted once,
 * {@link Immutable}. The lines are an element collection written after the route's insert in the same flush and never
 * touched again, as a cost sheet's breaks are.
 */
@Entity
@Immutable
@Table(name = "pricing_request_route", schema = "ordering")
public class PricingRequestRouteJpaEntity {

    /** One row of {@code ordering.pricing_request_route_line}. */
    @Embeddable
    public static class Line {

        @Column(name = "pricing_request_line_id", nullable = false, updatable = false)
        private UUID pricingRequestLineId;

        @Column(name = "producer_id", nullable = false, updatable = false)
        private UUID producerId;

        protected Line() {
        }

        public Line(UUID pricingRequestLineId, UUID producerId) {
            this.pricingRequestLineId = pricingRequestLineId;
            this.producerId = producerId;
        }

        public UUID getPricingRequestLineId() { return pricingRequestLineId; }
        public UUID getProducerId() { return producerId; }
    }

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;
    @Column(name = "pricing_request_id", nullable = false, updatable = false) private UUID pricingRequestId;
    @Column(name = "route_no", nullable = false, updatable = false) private short routeNo;
    @Column(name = "warehouse_id", nullable = false, updatable = false) private UUID warehouseId;
    @Column(name = "production_note", updatable = false, length = 1000) private String productionNote;
    @Column(name = "cause", nullable = false, updatable = false, length = 16) private String cause;
    @Column(name = "route_change_request_id", updatable = false) private UUID routeChangeRequestId;
    @Column(name = "locked_by", nullable = false, updatable = false) private UUID lockedBy;
    @Column(name = "locked_at", nullable = false, updatable = false) private Instant lockedAt;

    @ElementCollection(fetch = FetchType.LAZY)
    @CollectionTable(name = "pricing_request_route_line", schema = "ordering",
            joinColumns = @JoinColumn(name = "route_id"))
    private List<Line> lines = new ArrayList<>();

    protected PricingRequestRouteJpaEntity() {
    }

    public PricingRequestRouteJpaEntity(UUID id, UUID pricingRequestId, int routeNo, UUID warehouseId,
                                        String productionNote, String cause, UUID routeChangeRequestId, UUID lockedBy,
                                        Instant lockedAt, List<Line> lines) {
        this.id = id;
        this.pricingRequestId = pricingRequestId;
        this.routeNo = (short) routeNo;
        this.warehouseId = warehouseId;
        this.productionNote = productionNote;
        this.cause = cause;
        this.routeChangeRequestId = routeChangeRequestId;
        this.lockedBy = lockedBy;
        this.lockedAt = lockedAt;
        this.lines.addAll(lines);
    }

    public UUID getId() { return id; }
    public UUID getPricingRequestId() { return pricingRequestId; }
    public int getRouteNo() { return routeNo; }
    public UUID getWarehouseId() { return warehouseId; }
    public String getProductionNote() { return productionNote; }
    public String getCause() { return cause; }
    public UUID getRouteChangeRequestId() { return routeChangeRequestId; }
    public UUID getLockedBy() { return lockedBy; }
    public Instant getLockedAt() { return lockedAt; }
    public List<Line> getLines() { return Collections.unmodifiableList(lines); }
}
