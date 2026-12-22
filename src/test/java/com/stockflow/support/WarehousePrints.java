package com.stockflow.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

/**
 * What a warehouse prints, for tests (ADR-0023). A warehouse that declares nothing prints nothing, so it can neither be
 * chosen for an order of printed goods nor print them; the migration declared every method for the warehouses it found,
 * a warehouse a test makes has none until it asks here.
 */
public final class WarehousePrints {

    private WarehousePrints() {
    }

    /** {@code warehouseId} prints by every method the catalogue has, by the methods' own figures. */
    public static void everyMethod(JdbcTemplate jdbc, UUID warehouseId) {
        profile(jdbc, warehouseId);
        jdbc.update("INSERT INTO ordering.warehouse_print_method (warehouse_id, print_method_id) "
                + "SELECT ?, id FROM product.print_methods ON CONFLICT DO NOTHING", warehouseId);
    }

    /** {@code warehouseId} prints by {@code methodCodes} only; none: it prints nothing. */
    public static void only(JdbcTemplate jdbc, UUID warehouseId, String... methodCodes) {
        profile(jdbc, warehouseId);
        jdbc.update("DELETE FROM ordering.warehouse_print_method WHERE warehouse_id = ?", warehouseId);
        for (String code : methodCodes) {
            jdbc.update("INSERT INTO ordering.warehouse_print_method (warehouse_id, print_method_id) "
                    + "SELECT ?, id FROM product.print_methods WHERE code = ?", warehouseId, code);
        }
    }

    private static void profile(JdbcTemplate jdbc, UUID warehouseId) {
        jdbc.update("INSERT INTO ordering.warehouse_print_profile (warehouse_id, created_at) VALUES (?, NOW()) "
                + "ON CONFLICT DO NOTHING",
                warehouseId);
    }
}
