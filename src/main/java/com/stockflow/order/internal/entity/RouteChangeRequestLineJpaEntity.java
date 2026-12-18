package com.stockflow.order.internal.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.MapsId;
import jakarta.persistence.Table;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * {@code ordering.route_change_request_line} (V20270421000400): a line a route change touches. Only its two costs change,
 * once, at the costing ({@code tg_route_change_request_line_append}).
 */
@Entity
@Table(name = "route_change_request_line", schema = "ordering")
public class RouteChangeRequestLineJpaEntity {

    /** The line's key: its change and the pricing request line. */
    @Embeddable
    public static class Key implements Serializable {

        @Column(name = "route_change_request_id", nullable = false, updatable = false)
        private UUID routeChangeRequestId;

        @Column(name = "pricing_request_line_id", nullable = false, updatable = false)
        private UUID pricingRequestLineId;

        protected Key() {
        }

        public Key(UUID routeChangeRequestId, UUID pricingRequestLineId) {
            this.routeChangeRequestId = routeChangeRequestId;
            this.pricingRequestLineId = pricingRequestLineId;
        }

        public UUID getRouteChangeRequestId() { return routeChangeRequestId; }
        public UUID getPricingRequestLineId() { return pricingRequestLineId; }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && Objects.equals(routeChangeRequestId, key.routeChangeRequestId)
                    && Objects.equals(pricingRequestLineId, key.pricingRequestLineId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(routeChangeRequestId, pricingRequestLineId);
        }
    }

    @EmbeddedId
    private Key key;

    @MapsId("routeChangeRequestId")
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "route_change_request_id", nullable = false, updatable = false)
    private RouteChangeRequestJpaEntity change;

    @Column(name = "producer_id", updatable = false) private UUID producerId;
    @Column(name = "current_unit_cost", precision = 19, scale = 0) private BigDecimal currentUnitCost;
    @Column(name = "proposed_unit_cost", precision = 19, scale = 0) private BigDecimal proposedUnitCost;

    protected RouteChangeRequestLineJpaEntity() {
    }

    public RouteChangeRequestLineJpaEntity(UUID pricingRequestLineId, UUID producerId) {
        this.key = new Key(null, pricingRequestLineId);
        this.producerId = producerId;
    }

    void belongTo(RouteChangeRequestJpaEntity owner) {
        this.change = owner;
        this.key = new Key(owner.getId(), key.getPricingRequestLineId());
    }

    /** The costs, from the costing on. */
    public void cost(BigDecimal current, BigDecimal proposed) {
        this.currentUnitCost = current;
        this.proposedUnitCost = proposed;
    }

    public UUID getPricingRequestLineId() { return key.getPricingRequestLineId(); }
    public UUID getProducerId() { return producerId; }
    public BigDecimal getCurrentUnitCost() { return currentUnitCost; }
    public BigDecimal getProposedUnitCost() { return proposedUnitCost; }
}
