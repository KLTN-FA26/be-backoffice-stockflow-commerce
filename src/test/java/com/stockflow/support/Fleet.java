package com.stockflow.support;

import java.util.Locale;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Vehicles of a test's own vehicle type (kltn-docs 09 BR-48, BR-12): since V20270327000100 a load plan may use as
 * many vehicles of a type as its warehouse has AVAILABLE, so a test that declares a type of its own also gives a
 * warehouse that many vehicles of it. The demo seed gives the seeded types their old count at every warehouse
 * (V20270327000300). The plates are made up, unique per call.
 */
public final class Fleet {

    private Fleet() {
    }

    /** {@code count} AVAILABLE vehicles of {@code vehicleTypeId} at {@code warehouseId}. */
    public static void give(JdbcTemplate jdbc, UUID vehicleTypeId, UUID warehouseId, int count) {
        for (int i = 0; i < count; i++) {
            String key = "T" + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase(Locale.ROOT);
            jdbc.update("""
                    INSERT INTO fulfillment.vehicle (id, plate, plate_key, vehicle_type_id, warehouse_id, status,
                        version, created_at, created_by)
                    VALUES (?, ?, ?, ?, ?, 'AVAILABLE', 0, NOW(), 'test')""",
                    UUID.randomUUID(), key, key, vehicleTypeId, warehouseId);
        }
    }

    /** {@code count} AVAILABLE vehicles of {@code vehicleTypeId} at every warehouse. */
    public static void giveEveryWarehouse(JdbcTemplate jdbc, UUID vehicleTypeId, int count) {
        jdbc.queryForList("SELECT id FROM warehouse.warehouse", UUID.class)
                .forEach(warehouseId -> give(jdbc, vehicleTypeId, warehouseId, count));
    }
}
