package com.stockflow.fulfillment.internal.repository;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * The read behind the freight P&L's cost side (VC-15; HOP-DONG-API §1.12): one statement over the dispatched loads of
 * a period and the cartons that left on them, grouped by load, order and order line, so that a period of any length is
 * read in one round trip and no load or order is ever asked about on its own. Fulfillment's tables only (one schema
 * per module, no cross-schema JOIN): the order of a carton is its shipment's, its order line its pick line's.
 *
 * <p><b>The cartons on the vehicle at dispatch.</b> A {@code dispatch_load_package} row is a parcel scanned onto the
 * vehicle; one taken off again keeps its row, inactive, with the time it came off. What the vehicle carried when both
 * sides signed is every row loaded by then and not taken off before then - read from the times rather than from
 * {@code active} so that the answer stays the same whatever happens to the rows afterwards. The bounds are bound as
 * offset date-times, never as a {@code Timestamp}, which the driver sends without a zone for the server to read in its
 * own.</p>
 */
@Repository
public class FreightCostQueries {

    private final NamedParameterJdbcTemplate jdbc;

    FreightCostQueries(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * The cartons of one order line (or of parcels naming none) on one dispatched load.
     *
     * @param bookedPrice excluding VAT; null for a load booked before the price was recorded
     * @param orderLineId null for parcels that name no pick line
     * @param sized       cartons with all three sizes
     * @param volume      their volume, cm³; zero when none is sized
     * @param redelivered of the cartons, those a redelivery pick picked ({@code pick.redelivery_case_id} set)
     * @param priceSource the load's {@code booked_price_source}; null for a load booked before the price was recorded
     */
    public record LoadCartons(UUID loadId, String loadCode, Instant dispatchedAt, BigDecimal bookedPrice,
                              UUID orderId, UUID orderLineId, int cartons, int sized, BigDecimal volume,
                              int redelivered, String priceSource) {
    }

    /** Cartons of an order line that left for the first time (not on a redelivery pick). */
    public record FirstDelivered(UUID orderId, UUID orderLineId, int cartons) {
    }

    /**
     * One carton on a vehicle about to be booked: its load, its order and its order line (null when its pick line names
     * none).
     */
    public record VehicleCarton(UUID loadId, UUID orderId, UUID orderLineId) {
    }

    /**
     * The cartons a load's vehicle is to carry, for its trip budget (VC-11; HOP-DONG-API §1.9): the live cartons
     * (not removed, not voided) of the load's active shipments that the load plan placed on this vehicle. A shipment may
     * span several vehicles of its plan (LP-3), so its cartons placed on another vehicle are that vehicle's budget, not
     * this one's - VC-11 budgets "the goods on the vehicle". A vehicle the plan holds no placement for (a load of
     * before the layout was kept) takes every carton of its shipments, as §1.9 words it.
     */
    public List<VehicleCarton> cartonsOnVehicle(UUID loadId) {
        return cartonsOnVehicles(List.of(loadId));
    }

    /** {@link #cartonsOnVehicle} of several loads in one statement. */
    public List<VehicleCarton> cartonsOnVehicles(java.util.Collection<UUID> loadIds) {
        if (loadIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query("""
                        SELECT l.id AS load_id, s.order_id, pl.order_line_id
                          FROM fulfillment.dispatch_load l
                          JOIN fulfillment.dispatch_load_shipment ds ON ds.load_id = l.id AND ds.active
                          JOIN fulfillment.shipment s ON s.id = ds.shipment_id
                          JOIN fulfillment.package p ON p.shipment_id = ds.shipment_id
                                                    AND p.removed_at IS NULL AND p.voided_at IS NULL
                          LEFT JOIN fulfillment.pick_line pl ON pl.id = p.pick_line_id
                         WHERE l.id IN (:loadIds)
                           AND (l.load_plan_vehicle_id IS NULL
                                OR NOT EXISTS (SELECT 1 FROM fulfillment.load_placement v
                                                WHERE v.load_plan_vehicle_id = l.load_plan_vehicle_id)
                                OR EXISTS (SELECT 1 FROM fulfillment.load_placement v
                                            WHERE v.load_plan_vehicle_id = l.load_plan_vehicle_id
                                              AND v.package_id = p.id))
                         ORDER BY l.id, s.order_id, pl.order_line_id, p.id""",
                new MapSqlParameterSource("loadIds", loadIds),
                (rs, row) -> new VehicleCarton(rs.getObject("load_id", UUID.class),
                        rs.getObject("order_id", UUID.class), rs.getObject("order_line_id", UUID.class)));
    }

    /** Every load DISPATCHED in {@code [from, to)}, by load, order and order line, oldest load first. */
    public List<LoadCartons> dispatchedBetween(Instant from, Instant to) {
        return jdbc.query("""
                        SELECT l.id AS load_id, l.code, l.dispatched_at, l.booked_price, l.booked_price_source,
                               s.order_id, pl.order_line_id,
                               COUNT(*) AS cartons,
                               COUNT(p.length_cm * p.width_cm * p.height_cm) AS sized,
                               COALESCE(SUM(p.length_cm * p.width_cm * p.height_cm), 0) AS volume,
                               COUNT(*) FILTER (WHERE pk.redelivery_case_id IS NOT NULL) AS redelivered
                          FROM fulfillment.dispatch_load l
                          JOIN fulfillment.dispatch_load_package dlp ON dlp.load_id = l.id
                          JOIN fulfillment.package p ON p.id = dlp.package_id
                          JOIN fulfillment.shipment s ON s.id = dlp.shipment_id
                          LEFT JOIN fulfillment.pick_line pl ON pl.id = p.pick_line_id
                          LEFT JOIN fulfillment.pick pk ON pk.id = pl.pick_id
                         WHERE l.status = 'DISPATCHED'
                           AND l.dispatched_at >= :from AND l.dispatched_at < :to
                           AND dlp.loaded_at <= l.dispatched_at
                           AND (dlp.removed_at IS NULL OR dlp.removed_at > l.dispatched_at)
                         GROUP BY l.id, l.code, l.dispatched_at, l.booked_price, l.booked_price_source, s.order_id,
                                  pl.order_line_id
                         ORDER BY l.dispatched_at, l.id, s.order_id, pl.order_line_id""",
                new MapSqlParameterSource("from", OffsetDateTime.ofInstant(from, ZoneOffset.UTC))
                        .addValue("to", OffsetDateTime.ofInstant(to, ZoneOffset.UTC)),
                (rs, row) -> new LoadCartons(rs.getObject("load_id", UUID.class), rs.getString("code"),
                        rs.getObject("dispatched_at", OffsetDateTime.class).toInstant(),
                        rs.getBigDecimal("booked_price"), rs.getObject("order_id", UUID.class), rs.getObject("order_line_id", UUID.class),
                        rs.getInt("cartons"), rs.getInt("sized"), rs.getBigDecimal("volume"),
                        rs.getInt("redelivered"), rs.getString("booked_price_source")));
    }

    /**
     * The cartons of these orders on loads DISPATCHED before {@code before}, not on a redelivery pick, by order and
     * order line - on the vehicle at its dispatch, as {@link #dispatchedBetween} reads it.
     */
    public List<FirstDelivered> firstDeliveredBefore(Instant before, java.util.Collection<UUID> orderIds) {
        if (orderIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query("""
                        SELECT s.order_id, pl.order_line_id, COUNT(*) AS cartons
                          FROM fulfillment.dispatch_load l
                          JOIN fulfillment.dispatch_load_package dlp ON dlp.load_id = l.id
                          JOIN fulfillment.package p ON p.id = dlp.package_id
                          JOIN fulfillment.shipment s ON s.id = dlp.shipment_id
                          LEFT JOIN fulfillment.pick_line pl ON pl.id = p.pick_line_id
                          LEFT JOIN fulfillment.pick pk ON pk.id = pl.pick_id
                         WHERE l.status = 'DISPATCHED'
                           AND l.dispatched_at < :before
                           AND s.order_id IN (:orders)
                           AND pk.redelivery_case_id IS NULL
                           AND dlp.loaded_at <= l.dispatched_at
                           AND (dlp.removed_at IS NULL OR dlp.removed_at > l.dispatched_at)
                         GROUP BY s.order_id, pl.order_line_id""",
                new MapSqlParameterSource("before", OffsetDateTime.ofInstant(before, ZoneOffset.UTC))
                        .addValue("orders", orderIds),
                (rs, row) -> new FirstDelivered(rs.getObject("order_id", UUID.class),
                        rs.getObject("order_line_id", UUID.class), rs.getInt("cartons")));
    }
}
