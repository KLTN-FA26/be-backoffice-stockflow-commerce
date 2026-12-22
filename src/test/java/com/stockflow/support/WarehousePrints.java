package com.stockflow.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

/**
 * What a warehouse prints, for tests (ADR-0023): what its workshops in use declare. One with no workshop prints nothing,
 * so it can neither be chosen for an order of printed goods nor print them; the migration gave each warehouse it found
 * one workshop declaring every method, a warehouse a test makes has none until it asks here.
 */
public final class WarehousePrints {

    private WarehousePrints() {
    }

    /** {@code warehouseId}'s workshop, made when it has none, prints by every method the catalogue has, by their own figures. */
    public static UUID everyMethod(JdbcTemplate jdbc, UUID warehouseId) {
        UUID workshop = ensured(jdbc, warehouseId);
        jdbc.update("INSERT INTO ordering.workshop_print_method (workshop_id, print_method_id) "
                + "SELECT ?, id FROM product.print_methods ON CONFLICT DO NOTHING", workshop);
        return workshop;
    }

    /** {@code warehouseId}'s workshop, made when it has none, prints by {@code methodCodes} only; none: it prints nothing. */
    public static UUID only(JdbcTemplate jdbc, UUID warehouseId, String... methodCodes) {
        UUID workshop = ensured(jdbc, warehouseId);
        declare(jdbc, workshop, methodCodes);
        return workshop;
    }

    /** One more workshop in use of {@code warehouseId}, printing by {@code methodCodes}. */
    public static UUID another(JdbcTemplate jdbc, UUID warehouseId, String name, String... methodCodes) {
        UUID workshop = UUID.randomUUID();
        jdbc.update("INSERT INTO ordering.workshop (id, warehouse_id, code, name, created_at) VALUES (?, ?, ?, ?, NOW())",
                workshop, warehouseId, "T-" + workshop.toString().substring(0, 8).toUpperCase(java.util.Locale.ROOT),
                name);
        declare(jdbc, workshop, methodCodes);
        return workshop;
    }

    /** The workshop {@code warehouseId} got first. */
    public static UUID workshopOf(JdbcTemplate jdbc, UUID warehouseId) {
        return all(jdbc, warehouseId).getFirst();
    }

    private static UUID ensured(JdbcTemplate jdbc, UUID warehouseId) {
        List<UUID> found = all(jdbc, warehouseId);
        return found.isEmpty() ? another(jdbc, warehouseId, "Xưởng in") : found.getFirst();
    }

    private static List<UUID> all(JdbcTemplate jdbc, UUID warehouseId) {
        return jdbc.queryForList("SELECT id FROM ordering.workshop WHERE warehouse_id = ? ORDER BY created_at, code",
                UUID.class, warehouseId);
    }

    private static void declare(JdbcTemplate jdbc, UUID workshop, String... methodCodes) {
        jdbc.update("DELETE FROM ordering.workshop_print_method WHERE workshop_id = ?", workshop);
        for (String code : methodCodes) {
            jdbc.update("INSERT INTO ordering.workshop_print_method (workshop_id, print_method_id) "
                    + "SELECT ?, id FROM product.print_methods WHERE code = ?", workshop, code);
        }
    }
}
