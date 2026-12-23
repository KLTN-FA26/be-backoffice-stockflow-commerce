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
     * warehouse. Call it before any production order line names the SKU. Inside the caller's transaction.
     */
    public static UUID notMade(JdbcTemplate jdbc, UUID customerSkuId) {
        retireLive(jdbc, customerSkuId);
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

    /**
     * A set made for every run (SCREEN, IN_USE from birth, kept by nobody) of SKU {@code customerSkuId}, in place of
     * the SKU's live sets (retired REPLACED): a SKU whose plates have no keep-until day. Inside the caller's
     * transaction.
     */
    public static UUID perRun(JdbcTemplate jdbc, UUID customerSkuId) {
        retireLive(jdbc, customerSkuId);
        UUID set = Identifiers.newId();
        jdbc.update("""
                INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                                origin_snapshot_id, status, entered_by, entered_at)
                SELECT ?, 'SCREEN', 'PER_RUN', 2, 400000, 'PER_RUN', FALSE, c.design_snapshot_id, 'IN_USE',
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

    /**
     * A PARTIAL set of revision SKU {@code customerSkuId} on base {@code baseSetId} (its parent SKU's set, which the
     * revision is NOT added to), not made yet, in place of the set the SKU was born with (retired REPLACED, with its
     * history row): what the approval writes for a revision remaking part of its parent's plates
     * ({@code PlateSetService.recordAtApproval}, choice PARTIAL). One plate of 600,000, the base's method. Call it before
     * any production order line names the SKU. Inside the caller's transaction.
     */
    public static UUID partial(JdbcTemplate jdbc, UUID customerSkuId, UUID baseSetId) {
        retireLive(jdbc, customerSkuId);
        UUID set = Identifiers.newId();
        jdbc.update("""
                INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                                origin_snapshot_id, base_set_id, status, entered_by, entered_at)
                SELECT ?, b.method_code, 'REUSABLE', 1, 600000, 'PARTIAL', FALSE, c.design_snapshot_id, b.id,
                       'NOT_MADE', b.entered_by, NOW()
                  FROM product.customer_skus c, ordering.plate_set b WHERE c.id = ? AND b.id = ?""",
                set, customerSkuId, baseSetId);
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
     * SOAT-CODE-8 #3: a kept set of SKU {@code customerSkuId} the backfill wrote with no cost on record (NULL, never a
     * placeholder), not made, in place of the SKU's live sets (retired REPLACED): what a quote needing its making is
     * held back by until the Sales Manager enters the cost, or their price list prices it. Inside the caller's
     * transaction.
     */
    public static UUID backfilledWithNoCost(JdbcTemplate jdbc, UUID customerSkuId) {
        retireLive(jdbc, customerSkuId);
        UUID set = Identifiers.newId();
        jdbc.update("""
                INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                                origin_snapshot_id, status, entered_at)
                SELECT ?, 'FLEXO', 'REUSABLE', 4, NULL, 'BACKFILL', FALSE, c.design_snapshot_id, 'NOT_MADE', NOW()
                  FROM product.customer_skus c WHERE c.id = ?""", set, customerSkuId);
        jdbc.update("""
                INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
                SELECT ?, c.id, c.sku FROM product.customer_skus c WHERE c.id = ?""", set, customerSkuId);
        jdbc.update("""
                INSERT INTO ordering.plate_set_change (id, plate_set_id, action, changed_at)
                VALUES (?, ?, 'CREATED', NOW())""", Identifiers.newId(), set);
        return set;
    }

    /** Every live set of SKU {@code customerSkuId} retired REPLACED, with its history row. */
    private static void retireLive(JdbcTemplate jdbc, UUID customerSkuId) {
        jdbc.update("""
                INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_at)
                SELECT gen_random_uuid(), s.id, 'RETIRED', 'replaced by kept plates (test fixture)', NOW()
                  FROM ordering.plate_set s JOIN ordering.plate_set_sku p ON p.plate_set_id = s.id
                 WHERE p.customer_sku_id = ? AND s.status <> 'RETIRED'""", customerSkuId);
        jdbc.update("""
                UPDATE ordering.plate_set s SET status = 'RETIRED', retired_kind = 'REPLACED', retired_at = NOW()
                  FROM ordering.plate_set_sku p
                 WHERE p.plate_set_id = s.id AND p.customer_sku_id = ? AND s.status <> 'RETIRED'""", customerSkuId);
    }

    /**
     * Set {@code setId} made at the workshop of {@code warehouseId} on {@code madeOn}, with its MADE history row, as the first production
     * order going into production makes it - written as rows, for a test whose production chain is not the point, or
     * that needs a set made long ago (expired by its idle months). Inside the caller's transaction.
     */
    public static void made(JdbcTemplate jdbc, UUID setId, UUID warehouseId, java.time.LocalDate madeOn) {
        jdbc.update("""
                INSERT INTO ordering.plate_set_change (id, plate_set_id, action, holder_after, changed_by, changed_at)
                SELECT ?, s.id, 'MADE', ?, s.entered_by, NOW() FROM ordering.plate_set s WHERE s.id = ?""",
                Identifiers.newId(), WarehousePrints.workshopOf(jdbc, warehouseId), setId);
        jdbc.update("UPDATE ordering.plate_set SET status = 'IN_USE', holder_workshop_id = ?, made_on = ? WHERE id = ?",
                WarehousePrints.workshopOf(jdbc, warehouseId), madeOn, setId);
    }

    /**
     * A second kept FLEXO set of SKU {@code sku}, made at the workshop of {@code warehouseId} on {@code madeOn} and paid for - what a SKU
     * printed at two warehouses has (new plates made at the second). Written as a set from before the plate module
     * ({@code BACKFILL}, born in use): its fee state is NONE, nothing owed (QUYET-DINH-16-12 C5) - a set made through
     * {@link #made} keeps the OWED it was born with, as a making nobody carried does. Needs no base. Inside the caller's
     * transaction.
     */
    public static UUID keptAt(JdbcTemplate jdbc, String sku, UUID warehouseId, java.time.LocalDate madeOn) {
        UUID set = Identifiers.newId();
        jdbc.update("""
                INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                                origin_snapshot_id, status, holder_workshop_id, made_on, entered_by,
                                                entered_at)
                SELECT ?, 'FLEXO', 'REUSABLE', 4, 1500000, 'BACKFILL', FALSE, c.design_snapshot_id, 'IN_USE', ?, ?,
                       (SELECT u.id FROM identity.app_user u WHERE u.status = 'ACTIVE' ORDER BY u.created_at, u.id
                         LIMIT 1), NOW()
                  FROM product.customer_skus c WHERE c.sku = ?""", set, WarehousePrints.workshopOf(jdbc, warehouseId),
                madeOn, sku);
        jdbc.update("""
                INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
                SELECT ?, c.id, c.sku FROM product.customer_skus c WHERE c.sku = ?""", set, sku);
        jdbc.update("""
                INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_after, holder_after, changed_by,
                                                       changed_at)
                SELECT ?, s.id, 'CREATED', s.cost, s.holder_workshop_id, s.entered_by, s.entered_at
                  FROM ordering.plate_set s WHERE s.id = ?""", Identifiers.newId(), set);
        return set;
    }

    /**
     * SKU {@code sku} prints with set {@code setId} too, as a revision reusing its parent's plates leaves it
     * ({@code REUSE_PARENT}). Inside the caller's transaction.
     */
    public static void share(JdbcTemplate jdbc, UUID setId, String sku) {
        jdbc.update("""
                INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
                SELECT ?, c.id, c.sku FROM product.customer_skus c WHERE c.sku = ?""", setId, sku);
    }

    /**
     * {@link #share}, in place of the SKU's own live sets (retired REPLACED): a revision that reuses its parent's set
     * whole and prints with nothing else. Inside the caller's transaction.
     */
    public static void shareInstead(JdbcTemplate jdbc, UUID setId, UUID customerSkuId) {
        retireLive(jdbc, customerSkuId);
        jdbc.update("""
                INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
                SELECT ?, c.id, c.sku FROM product.customer_skus c WHERE c.id = ?""", setId, customerSkuId);
    }

    /**
     * Every customer order of SKU {@code sku} still open is cancelled, as Sales cancel an order before it is produced:
     * nothing more will be produced for it ({@code ordering.plate_set_still_needed}). Committed.
     */
    public static void endOrdersOf(JdbcTemplate jdbc, org.springframework.transaction.support.TransactionTemplate tx,
                                   String sku) {
        tx.executeWithoutResult(s -> jdbc.update("""
                UPDATE ordering.customer_order o SET status = 'CANCELLED', cancellation_reason = 'test',
                       cancellation_reason_code = 'OTHER'
                 WHERE o.status NOT IN ('DELIVERED', 'RETURNED', 'REFUNDED', 'PARTIALLY_REFUNDED', 'COMPLETED',
                                        'CANCELLED', 'CLOSED')
                   AND EXISTS (SELECT 1 FROM ordering.order_line l WHERE l.order_id = o.id AND l.sku = ?)""", sku));
    }

    /**
     * B2.5: SKU {@code customerSkuId}'s plates made, paid for and usable - a kept FLEXO set in use at the demo's
     * HCM warehouse since today, in place of the one it was born with: what a SKU produced before has, so a quote of it
     * carries no plate fee (KE-HOACH 3.11.5: refused for a usable set). Its fee state is NONE ({@link #keptAt}).
     * Inside the caller's transaction.
     */
    public static UUID usable(JdbcTemplate jdbc, UUID customerSkuId) {
        return usable(jdbc, customerSkuId, java.time.LocalDate.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh")));
    }

    /** {@link #usable}, made on {@code madeOn} - long ago for plates past their idle months. */
    public static UUID usable(JdbcTemplate jdbc, UUID customerSkuId, java.time.LocalDate madeOn) {
        retireLive(jdbc, customerSkuId);
        UUID warehouse = DemoData.WAREHOUSE_HCM;
        String sku = jdbc.queryForObject("SELECT sku FROM product.customer_skus WHERE id = ?", String.class,
                customerSkuId);
        return keptAt(jdbc, sku, warehouse, madeOn);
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
