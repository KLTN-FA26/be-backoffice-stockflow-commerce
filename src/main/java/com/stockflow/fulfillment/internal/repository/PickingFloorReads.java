package com.stockflow.fulfillment.internal.repository;

import com.stockflow.fulfillment.api.FulfillmentFloorQueries.Shift;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The plain-SQL reads of the warehouse floor dashboard over {@code fulfillment}: one statement each, the tallies of a
 * task's lines grouped in the database rather than its lines loaded to be counted.
 */
@Repository
public class PickingFloorReads {

    /** A pick task with the tallies of its lines. */
    public record OpenTask(UUID taskId, String taskNumber, UUID orderId, String orderNumber, String status,
                           String destination, String stagingLocationCode, Instant assignedAt, Instant startedAt,
                           UUID deliveryBatchId, int cartons, int pickedCartons, int shortCartons, int openCartons) {
    }

    private final NamedParameterJdbcTemplate jdbc;

    PickingFloorReads(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Every open (PENDING or PICKING) task of {@code userId} in {@code warehouseId}, at most {@code cap}: the task changed
     * last first, like every list (owner decision SORT-COL-0303, WF04: also "the tasks assigned to me"). A scan, a short
     * report or the start of picking touches its task, so the one being worked is on top.
     */
    public List<OpenTask> openTasksOf(UUID userId, UUID warehouseId, int cap) {
        return jdbc.query("""
                SELECT p.id, p.task_number, p.order_id, p.order_number, p.status, p.destination,
                       p.staging_location_code, p.assigned_at, p.started_at, p.delivery_batch_id,
                       count(l.id) FILTER (WHERE l.status <> 'CANCELLED') AS cartons,
                       count(l.id) FILTER (WHERE l.status IN ('PICKED', 'STAGED')) AS picked,
                       count(l.id) FILTER (WHERE l.status = 'SHORT') AS short,
                       count(l.id) FILTER (WHERE l.status = 'OPEN') AS open
                  FROM fulfillment.pick p
                  LEFT JOIN fulfillment.pick_line l ON l.pick_id = p.id
                 WHERE p.assigned_user_id = :user AND p.warehouse_id = :warehouse
                   AND p.status IN ('PENDING', 'PICKING')
                 GROUP BY p.id
                 ORDER BY coalesce(p.last_modified_at, p.created_at) DESC, p.id DESC
                 LIMIT :cap""", new MapSqlParameterSource("user", userId).addValue("warehouse", warehouseId)
                .addValue("cap", cap), (rs, n) -> new OpenTask(rs.getObject("id", UUID.class),
                rs.getString("task_number"), rs.getObject("order_id", UUID.class), rs.getString("order_number"),
                rs.getString("status"), rs.getString("destination"), rs.getString("staging_location_code"),
                instant(rs.getTimestamp("assigned_at")), instant(rs.getTimestamp("started_at")),
                rs.getObject("delivery_batch_id", UUID.class), rs.getInt("cartons"), rs.getInt("picked"),
                rs.getInt("short"), rs.getInt("open")));
    }

    /** How many open tasks {@code userId} has in {@code warehouseId}. */
    public long countOpenTasksOf(UUID userId, UUID warehouseId) {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM fulfillment.pick
                 WHERE assigned_user_id = :user AND warehouse_id = :warehouse AND status IN ('PENDING', 'PICKING')""",
                new MapSqlParameterSource("user", userId).addValue("warehouse", warehouseId), Long.class);
        return count == null ? 0 : count;
    }

    /**
     * {@code userId}'s cartons in {@code warehouseId} over [from, to): scanned at picking, checked and labelled at the
     * station, put back. A line short from the start picked nothing and is not counted.
     */
    public Shift shiftOf(UUID userId, UUID warehouseId, Instant from, Instant to) {
        MapSqlParameterSource params = new MapSqlParameterSource("user", userId).addValue("warehouse", warehouseId)
                .addValue("from", Timestamp.from(from)).addValue("to", Timestamp.from(to));
        return jdbc.queryForObject("""
                SELECT
                  (SELECT count(*) FROM fulfillment.pick_line l JOIN fulfillment.pick p ON p.id = l.pick_id
                    WHERE p.warehouse_id = :warehouse AND l.picked_by = :user AND l.picked_qty > 0
                      AND l.picked_at >= :from AND l.picked_at < :to) AS picked,
                  (SELECT count(*) FROM fulfillment.package k JOIN fulfillment.pack c ON c.id = k.pack_id
                     JOIN fulfillment.pick p ON p.id = c.pick_id
                    WHERE p.warehouse_id = :warehouse AND k.checked_by = :user
                      AND k.checked_at >= :from AND k.checked_at < :to) AS checked,
                  (SELECT count(*) FROM fulfillment.package k JOIN fulfillment.pack c ON c.id = k.pack_id
                     JOIN fulfillment.pick p ON p.id = c.pick_id
                    WHERE p.warehouse_id = :warehouse AND k.labeled_by = :user
                      AND k.labeled_at >= :from AND k.labeled_at < :to) AS labeled,
                  (SELECT count(*) FROM fulfillment.pick_line l JOIN fulfillment.pick p ON p.id = l.pick_id
                    WHERE p.warehouse_id = :warehouse AND l.put_back_by = :user
                      AND l.put_back_at >= :from AND l.put_back_at < :to) AS put_back""", params,
                (rs, n) -> new Shift(rs.getLong("picked"), rs.getLong("checked"), rs.getLong("labeled"),
                        rs.getLong("put_back")));
    }

    private static Instant instant(Timestamp at) {
        return at == null ? null : at.toInstant();
    }
}
