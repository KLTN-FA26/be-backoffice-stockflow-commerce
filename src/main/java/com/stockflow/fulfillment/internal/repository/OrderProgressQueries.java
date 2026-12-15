package com.stockflow.fulfillment.internal.repository;

import com.stockflow.fulfillment.internal.domain.OrderProgressSteps;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Fulfillment's facts behind an order's progress by delivery batch: each batch's own pick with its carton check
 * session, and the shipments of those picks with the vehicle carrying each and its journey's milestones. Two
 * statements over the whole order, inside schema {@code fulfillment} - never one per batch. A redelivery's or a
 * make-up's pick is not the batch's own (they have their own cases and cards) and is left out.
 */
@Repository
public class OrderProgressQueries {

    /** A batch's pick, keyed by its batch. */
    public record BatchPick(UUID batchId, OrderProgressSteps.Pick pick) {
    }

    /** A shipment of a batch's pick, keyed by its batch. */
    public record BatchLeg(UUID batchId, OrderProgressSteps.Leg leg) {
    }

    private final NamedParameterJdbcTemplate jdbc;

    OrderProgressQueries(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The order's batch picks not cancelled, oldest first, with their carton check sessions. One statement. */
    public List<BatchPick> picks(UUID orderId) {
        return jdbc.query("""
                SELECT p.delivery_batch_id, p.status, p.assigned_user_id, p.created_at, p.started_at, p.picked_at,
                       p.staged_at, k.status AS pack_status, k.started_by, k.started_at AS pack_started_at,
                       k.packed_at
                  FROM fulfillment.pick p
                  LEFT JOIN fulfillment.pack k ON k.pick_id = p.id AND k.status <> 'CANCELLED'
                 WHERE p.order_id = :order AND p.status <> 'CANCELLED' AND p.delivery_batch_id IS NOT NULL
                   AND p.redelivery_case_id IS NULL AND p.make_up_card_id IS NULL
                 ORDER BY p.created_at, p.id""", Map.of("order", orderId), (rs, n) -> new BatchPick(
                rs.getObject("delivery_batch_id", UUID.class), new OrderProgressSteps.Pick(rs.getString("status"),
                rs.getObject("assigned_user_id", UUID.class), instant(rs, "created_at"), instant(rs, "started_at"),
                instant(rs, "picked_at"), instant(rs, "staged_at"), rs.getString("pack_status"),
                rs.getObject("started_by", UUID.class), instant(rs, "pack_started_at"), instant(rs, "packed_at"))));
    }

    /**
     * The shipments of the order's batch picks, cancelled ones left out, each with the trip carrying it - the one it
     * left on, else the live trip whose manifest names it - and that trip's first journey milestone and the shipment's
     * own ARRIVED. One statement.
     */
    public List<BatchLeg> legs(UUID orderId) {
        return jdbc.query("""
                SELECT p.delivery_batch_id, s.id, s.status, s.handed_over_at, s.outcome_at,
                       l.status AS load_status, COALESCE(l.assigned_at, l.booked_at) AS vehicle_at, l.dispatched_at,
                       l.driver_user_id, l.driver_name,
                       (SELECT min(COALESCE(m.carrier_reported_at, m.recorded_at))
                          FROM fulfillment.tracking_milestone m
                         WHERE m.load_id = l.id AND m.milestone IN ('DEPARTED', 'PICKED_UP', 'IN_TRANSIT'))
                           AS on_the_way_at,
                       (SELECT min(m.recorded_at) FROM fulfillment.tracking_milestone m
                         WHERE m.shipment_id = s.id AND m.milestone = 'ARRIVED') AS arrived_at
                  FROM fulfillment.shipment s
                  JOIN fulfillment.pack k ON k.id = s.pack_id
                  JOIN fulfillment.pick p ON p.id = k.pick_id
                  LEFT JOIN LATERAL (
                       SELECT d.id, d.status, d.assigned_at, d.booked_at, d.dispatched_at, d.driver_user_id,
                              d.driver_name
                         FROM fulfillment.dispatch_load d
                        WHERE d.status <> 'CANCELLED'
                          AND (d.id = s.load_id
                               OR EXISTS (SELECT 1 FROM fulfillment.dispatch_load_shipment ds
                                           WHERE ds.load_id = d.id AND ds.shipment_id = s.id AND ds.active))
                        ORDER BY (d.id = s.load_id) DESC, d.created_at DESC, d.id DESC
                        LIMIT 1) l ON TRUE
                 WHERE s.order_id = :order AND s.status <> 'CANCELLED' AND p.delivery_batch_id IS NOT NULL
                   AND p.redelivery_case_id IS NULL AND p.make_up_card_id IS NULL
                 ORDER BY s.ready_at, s.id""", Map.of("order", orderId), (rs, n) -> new BatchLeg(
                rs.getObject("delivery_batch_id", UUID.class), new OrderProgressSteps.Leg(
                rs.getObject("id", UUID.class), rs.getString("status"), instant(rs, "handed_over_at"),
                instant(rs, "outcome_at"), rs.getString("load_status"), instant(rs, "vehicle_at"),
                instant(rs, "dispatched_at"), rs.getObject("driver_user_id", UUID.class),
                rs.getString("driver_name"), instant(rs, "on_the_way_at"), instant(rs, "arrived_at"))));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp at = rs.getTimestamp(column);
        return at == null ? null : at.toInstant();
    }
}
