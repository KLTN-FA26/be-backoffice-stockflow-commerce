package com.stockflow.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Locale;
import java.util.UUID;

/**
 * A vehicle and a driver of the company for a trip, for the integration tests that hand a trip over (kltn-docs 09 BR-42,
 * BR-49; XR-2): since V20270329000100 a trip leaves only once it is ASSIGNED, and nothing is booked any more. Each call
 * makes a fresh crew at the trip's warehouse - an AVAILABLE vehicle of its plan vehicle's type, with a made-up plate,
 * and an ACTIVE account of the role DRIVER assigned to the warehouse, with an ACTIVE profile there - so two trips never
 * share one (BR-49) and the demo crews stay free. {@link #body} is what {@code POST /loads/{id}/assignment} takes.
 */
public final class TripCrews {

    /** What a trip was given. */
    public record Crew(UUID vehicleId, String plate, UUID driverUserId, String driverName) {
    }

    private TripCrews() {
    }

    /** A new crew for the trip {@code loadId}: its warehouse, its plan vehicle's type. */
    public static Crew forTrip(JdbcTemplate jdbc, Object loadId) {
        var trip = jdbc.queryForMap("""
                SELECT l.warehouse_id, v.vehicle_type_id
                  FROM fulfillment.dispatch_load l
                  JOIN fulfillment.load_plan_vehicle v ON v.id = l.load_plan_vehicle_id
                 WHERE l.id = ?::uuid""", loadId.toString());
        return at(jdbc, (UUID) trip.get("warehouse_id"), (UUID) trip.get("vehicle_type_id"));
    }

    /** A new crew at {@code warehouseId} with a vehicle of {@code vehicleTypeId}. */
    public static Crew at(JdbcTemplate jdbc, UUID warehouseId, UUID vehicleTypeId) {
        String key = "C" + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase(Locale.ROOT);
        UUID vehicle = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO fulfillment.vehicle (id, plate, plate_key, vehicle_type_id, warehouse_id, status, version,
                    created_at, created_by)
                VALUES (?, ?, ?, ?, ?, 'AVAILABLE', 0, NOW(), 'test')""", vehicle, key, key, vehicleTypeId, warehouseId);
        UUID driver = UUID.randomUUID();
        String name = "Tai xe " + key;
        jdbc.update("""
                INSERT INTO identity.app_user (id, username, email, password_hash, full_name, status, version,
                    created_at)
                VALUES (?, ?, ?, '!test-no-login', ?, 'ACTIVE', 0, NOW())""", driver, "driver-" + driver,
                "driver-" + driver + "@example.com", name);
        jdbc.update("""
                INSERT INTO identity.user_role (id, user_id, role_id, version, created_at)
                SELECT gen_random_uuid(), ?, id, 0, NOW() FROM identity.app_role WHERE code = 'DRIVER'""", driver);
        jdbc.update("""
                INSERT INTO identity.user_warehouse (id, user_id, warehouse_id, version, created_at)
                VALUES (gen_random_uuid(), ?, ?, 0, NOW())""", driver, warehouseId);
        DriverProfiles.give(jdbc, driver, warehouseId);
        return new Crew(vehicle, key, driver, name);
    }

    /** The assignment's body for {@code crew} against the trip's {@code version}. */
    public static String body(Crew crew, long version) {
        return "{\"vehicleId\":\"" + crew.vehicleId() + "\",\"driverUserId\":\"" + crew.driverUserId()
                + "\",\"version\":" + version + "}";
    }

    /** The trip's version now, as the assignment asks for it. */
    public static long version(JdbcTemplate jdbc, Object loadId) {
        Long version = jdbc.queryForObject("SELECT version FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                Long.class, loadId.toString());
        return version == null ? 0 : version;
    }

    /**
     * Makes the trip {@code loadId} one of before - booked outside the system and being loaded (LOADING), with the plate,
     * driver and waybill number of its booking - as the tests of what such a trip still does need: nothing reaches
     * LOADING any more, so the history is written on purpose ({@code fulfillment.replay_history}, V20270329000100).
     * Run it in a transaction of its own.
     */
    public static void loadingOfBefore(JdbcTemplate jdbc, Object loadId, String plate, String driver, String waybill) {
        jdbc.execute("SET LOCAL fulfillment.replay_history = 'on'");
        jdbc.update("""
                UPDATE fulfillment.dispatch_load
                   SET status = 'LOADING', vehicle_plate = ?, driver_name = ?, driver_phone = '0900000000',
                       waybill_no = ?, booked_at = NOW(), booked_by = NULL, loading_started_at = NOW(),
                       version = version + 1, last_modified_at = NOW()
                 WHERE id = ?::uuid""", plate, driver, waybill, loadId.toString());
    }
}
