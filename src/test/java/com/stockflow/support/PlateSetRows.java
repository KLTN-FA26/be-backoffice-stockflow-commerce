package com.stockflow.support;

import com.stockflow.common.id.Identifiers;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

/**
 * The plate set a customer SKU is born with (KE-HOACH 3.11.3; SOAT-THIET-KE #3), written as rows next to the SKU a test
 * writes as rows ({@link CustomerSkuRows} and the tests that insert {@code product.customer_skus} themselves): the
 * approval writes it through {@code design :: spi PlateSets} in the same transaction, so a SKU without one is a world
 * the application cannot make, and a production order line of it would be refused
 * ({@code tg_production_order_line_plate_set}).
 *
 * <p>The set is the one the approval would write for the SKU's snapshot: its print method and plate count; a method
 * whose plates are made for every run ({@code SCREEN}, what {@link ApprovedPrint} freezes) gets a PER_RUN set, IN_USE
 * from birth and kept by nobody; any other a NEW_DESIGN set, NOT_MADE, made when its first production order goes into
 * production. Entered by the earliest active user (the coordinator who approved does not matter to these tests).</p>
 */
public final class PlateSetRows {

    private PlateSetRows() {
    }

    /** Writes the set of SKU {@code customerSkuId}, from its snapshot; inside the caller's transaction. */
    public static UUID forSku(JdbcTemplate jdbc, UUID customerSkuId) {
        UUID set = Identifiers.newId();
        int written = jdbc.update("""
                INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                                origin_snapshot_id, status, entered_by, entered_at)
                SELECT ?, m.code, m.plate_reuse, coalesce(s.plate_count, 1),
                       CASE m.plate_reuse WHEN 'PER_RUN' THEN 400000 ELSE 1200000 END,
                       CASE m.plate_reuse WHEN 'PER_RUN' THEN 'PER_RUN' ELSE 'NEW_DESIGN' END, FALSE, s.id,
                       CASE m.plate_reuse WHEN 'PER_RUN' THEN 'IN_USE' ELSE 'NOT_MADE' END,
                       (SELECT u.id FROM identity.app_user u WHERE u.status = 'ACTIVE' ORDER BY u.created_at, u.id
                         LIMIT 1), NOW()
                  FROM product.customer_skus c
                  JOIN design.design_snapshot s ON s.id = c.design_snapshot_id
                  JOIN product.print_methods m ON m.code = coalesce(s.print_method_code, 'SCREEN')
                 WHERE c.id = ?""", set, customerSkuId);
        if (written != 1) {
            throw new IllegalStateException("No customer SKU " + customerSkuId + " with a snapshot to give a set");
        }
        jdbc.update("""
                INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
                SELECT ?, c.id, c.sku FROM product.customer_skus c WHERE c.id = ?""", set, customerSkuId);
        jdbc.update("""
                INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_after, changed_by, changed_at)
                SELECT ?, s.id, 'CREATED', s.cost, s.entered_by, s.entered_at FROM ordering.plate_set s WHERE s.id = ?""",
                Identifiers.newId(), set);
        return set;
    }

    /**
     * A FLEXO set of SKU {@code customerSkuId} not made yet, in place of the one it was born with (retired REPLACED,
     * with its history row): what a SKU approved with kept plates has, so its first production order makes them at its
     * producer. Call it before any production order line names the SKU. Inside the caller's transaction.
     */
    public static UUID notMade(JdbcTemplate jdbc, UUID customerSkuId) {
        jdbc.update("""
                INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_at)
                SELECT gen_random_uuid(), s.id, 'RETIRED', 'replaced by kept plates (test fixture)', NOW()
                  FROM ordering.plate_set s JOIN ordering.plate_set_sku p ON p.plate_set_id = s.id
                 WHERE p.customer_sku_id = ? AND s.status <> 'RETIRED'""", customerSkuId);
        jdbc.update("""
                UPDATE ordering.plate_set s SET status = 'RETIRED', retired_kind = 'REPLACED', retired_at = NOW()
                  FROM ordering.plate_set_sku p
                 WHERE p.plate_set_id = s.id AND p.customer_sku_id = ? AND s.status <> 'RETIRED'""", customerSkuId);
        UUID set = Identifiers.newId();
        jdbc.update("""
                INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                                origin_snapshot_id, status, entered_by, entered_at)
                SELECT ?, 'FLEXO', 'REUSABLE', 4, 1500000, 'NEW_DESIGN', FALSE, c.design_snapshot_id, 'NOT_MADE',
                       (SELECT u.id FROM identity.app_user u WHERE u.status = 'ACTIVE' ORDER BY u.created_at, u.id
                         LIMIT 1), NOW()
                  FROM product.customer_skus c WHERE c.id = ?""", set, customerSkuId);
        jdbc.update("""
                INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
                SELECT ?, c.id, c.sku FROM product.customer_skus c WHERE c.id = ?""", set, customerSkuId);
        jdbc.update("""
                INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_after, changed_by, changed_at)
                SELECT ?, s.id, 'CREATED', s.cost, s.entered_by, s.entered_at FROM ordering.plate_set s WHERE s.id = ?""",
                Identifiers.newId(), set);
        return set;
    }

    /** {@link #notMade} of the SKU named {@code sku}. */
    public static UUID notMade(JdbcTemplate jdbc, String sku) {
        return notMade(jdbc, jdbc.queryForObject("SELECT id FROM product.customer_skus WHERE sku = ?", UUID.class, sku));
    }

    /** {@link #forSku} of the SKU named {@code sku}. */
    public static UUID forSku(JdbcTemplate jdbc, String sku) {
        return forSku(jdbc, jdbc.queryForObject("SELECT id FROM product.customer_skus WHERE sku = ?", UUID.class, sku));
    }
}
