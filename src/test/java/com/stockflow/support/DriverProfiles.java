package com.stockflow.support;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Driver profiles for a test (kltn-docs 09 BR-48; V20270328000200): an account of the role DRIVER assigned to a
 * warehouse comes from {@link StaffFixtures#staff}; this gives it a profile there as the warehouse manager would, with
 * its CREATED log entry. The demo seed gives every ACTIVE warehouse two (V20270328000400).
 */
public final class DriverProfiles {

    private DriverProfiles() {
    }

    /** An ACTIVE profile of {@code userId} at {@code warehouseId}, licence class C; returns the profile's id. */
    public static UUID give(JdbcTemplate jdbc, UUID userId, UUID warehouseId) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO fulfillment.driver_profile (id, user_id, warehouse_id, license_class, phone, status,
                    version, created_at, created_by)
                VALUES (?, ?, ?, 'C', '0912000000', 'ACTIVE', 0, NOW(), 'test')""", id, userId, warehouseId);
        jdbc.update("""
                INSERT INTO fulfillment.driver_profile_change (id, driver_profile_id, kind, warehouse_id, license_class,
                    phone, status, version, created_at, created_by)
                VALUES (?, ?, 'CREATED', ?, 'C', '0912000000', 'ACTIVE', 0, NOW(), 'test')""",
                UUID.randomUUID(), id, warehouseId);
        return id;
    }
}
