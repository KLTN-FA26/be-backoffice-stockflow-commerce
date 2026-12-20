package com.stockflow.support;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.id.Identifiers;
import jakarta.persistence.EntityManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.UUID;

/**
 * A cost in force for a SKU a test created. Since the quote rework of 18/12 (ADR-0022, D3, D4) a cost is entered on a
 * pricing request line only: the SKU-level sheets of before are CLOSED and an ACTIVE sheet names its request
 * ({@code ck_sku_cost_sheet_in_force_of_request}). So a sheet here is the cost of a pricing request of its own - a
 * REORDER of that one SKU, {@value #CARTONS} cartons in one batch, confirmed feasible (a producer this fixture registers
 * prints every method, {@code tg_pricing_request_producible}) and costed - with exactly one break, at 1 carton ({@code tg_sku_cost_break_request_single}).
 *
 * <p>Written as rows, the way the services leave them, in one transaction per call: a test about the sheet readers
 * (expiry, digest, comparison, the margin bands) needs a sheet in force, not the pricing request flow, which
 * {@link PricingRequests} drives through the domain. A quote test draws its quote through {@link DrawnQuotes}, which
 * costs the request it draws from.</p>
 */
public final class CostSheetRows {

    /** The unit cost {@link #requestSheet(JdbcTemplate, TransactionTemplate, EntityManager, String)} gives: 1,000 VND. */
    public static final long UNIT_COST = 1_000;

    /** Cartons the own request of a sheet asks. */
    public static final int CARTONS = 10;

    private CostSheetRows() {
    }

    /** A sheet of {@value #UNIT_COST} VND per unit for {@code sku}, valid for a year, in a request of its own; its id. */
    public static UUID requestSheet(JdbcTemplate jdbc, TransactionTemplate tx, EntityManager em, String sku) {
        return requestSheet(jdbc, tx, em, sku, UNIT_COST);
    }

    /** A sheet of {@code unitCost} VND per unit for {@code sku}, valid for a year, in a request of its own; its id. */
    public static UUID requestSheet(JdbcTemplate jdbc, TransactionTemplate tx, EntityManager em, String sku,
                                    long unitCost) {
        UUID accountant = tx.execute(s -> ReferenceRows.user(em));
        LocalDate today = LocalDate.now(BusinessCalendar.ZONE);
        return sheet(jdbc, tx, sku, accountant, today, today.plusYears(1), new long[][] {{1, unitCost}});
    }

    /**
     * A sheet of {@code sku} with this one break ({@code {1, unitCost}}) and validity, entered now by
     * {@code enteredBy}, as the cost of a COSTED pricing request of its own. Its id. A sheet whose last day is already
     * past is entered at the start of its first day (Vietnam time), as it would have been then: a sheet ends on or
     * after the day it is entered ({@code ck_sku_cost_sheet_window}).
     *
     * @throws IllegalArgumentException for breaks other than one at 1 carton: a request's sheet has no "from N cartons"
     */
    public static UUID sheet(JdbcTemplate jdbc, TransactionTemplate tx, String sku, UUID enteredBy, LocalDate validFrom,
                             LocalDate validUntil, long[][] breaks) {
        if (breaks.length != 1 || breaks[0][0] != 1) {
            throw new IllegalArgumentException("a pricing request's sheet has exactly one break, at 1 carton (D3)");
        }
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            UUID request = costedRequest(jdbc, sku, enteredBy);
            jdbc.update("""
                    INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from,
                        valid_until, origin, entered_by, entered_at, version, created_at, pricing_request_id)
                    SELECT ?, c.id, c.sku, c.customer_id, 'ACTIVE', ?, ?, 'ENTERED', ?, at.entered, 0, at.entered,
                           r.id
                      FROM product.customer_skus c
                     CROSS JOIN ordering.pricing_request r
                     CROSS JOIN (SELECT CASE WHEN ?::date >= (NOW() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date THEN NOW()
                                             ELSE ?::date::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh' END AS entered) at
                     WHERE c.sku = ? AND r.id = ?""", id, validFrom, validUntil, enteredBy, validUntil, validFrom,
                    sku, request);
            jdbc.update("INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost) VALUES (?, 1, ?)",
                    id, breaks[0][1]);
            jdbc.update("INSERT INTO ordering.sku_cost_sheet_change (id, cost_sheet_id, sku, action, changed_by, "
                    + "changed_at, created_at) VALUES (?, ?, ?, 'ENTERED', ?, NOW(), NOW())", Identifiers.newId(), id,
                    sku, enteredBy);
        });
        return id;
    }

    /** The pricing request a sheet costs. */
    public static UUID requestOf(JdbcTemplate jdbc, UUID sheetId) {
        return jdbc.queryForObject("SELECT pricing_request_id FROM ordering.sku_cost_sheet WHERE id = ?", UUID.class,
                sheetId);
    }

    /**
     * A REORDER request of {@code sku} alone, confirmed, confirmed feasible and moved to COSTED by {@code by} in the caller's
     * transaction, its cost still to be written in the same transaction (checked at commit). Its id.
     */
    private static UUID costedRequest(JdbcTemplate jdbc, String sku, UUID by) {
        UUID request = Identifiers.newId();
        UUID line = Identifiers.newId();
        UUID producer = Identifiers.newId();
        long seq = jdbc.queryForObject("SELECT nextval('ordering.pricing_request_number_seq')", Long.class);
        String number = "YCG-" + LocalDate.now(BusinessCalendar.ZONE).toString().replace("-", "") + "-"
                + String.format("%04d", seq);
        jdbc.update("INSERT INTO ordering.producer (id, code, name, channel, status, address) "
                + "VALUES (?, ?, 'Xuong in thu', 'PDF', 'ACTIVE', 'KCN Tan Binh, TP HCM')", producer,
                "FX-" + producer.toString().substring(24).toUpperCase());
        jdbc.update("""
                INSERT INTO ordering.pricing_request (id, request_number, revision_no, root_id, customer_id, source,
                    status, batch_count, delivery_recipient_name, delivery_phone, delivery_line1, delivery_ward_code,
                    delivery_ward_name, delivery_province_code, delivery_province_name, delivery_country_code,
                    confirmed_by, confirmed_at, route_due_at)
                SELECT ?, ?, 1, ?, c.customer_id, 'REORDER', 'AWAITING_ROUTE', 1, 'Nguyen Van Nhan', '0901234567',
                       '12 Nguyen Hue', '26734', 'Phuong Ben Nghe', '79', 'Thanh pho Ho Chi Minh', 'VN', ?, NOW(),
                       NOW() + interval '8 hours'
                  FROM product.customer_skus c WHERE c.sku = ?""", request, number, request, by, sku);
        int lines = jdbc.update("""
                INSERT INTO ordering.pricing_request_line (id, pricing_request_id, line_no, customer_sku_id, sku,
                    design_snapshot_id, uom_conversion_id, units_per_carton, cartons, batch_cartons)
                SELECT ?, ?, 1, c.id, c.sku, c.design_snapshot_id, u.id, u.factor, ?, ARRAY[?]::integer[]
                  FROM product.customer_skus c
                  JOIN LATERAL (SELECT v.id, v.factor FROM inventory.uom_conversions v
                                 WHERE v.variant_id = c.variant_id AND v.active ORDER BY v.factor DESC LIMIT 1) u ON TRUE
                 WHERE c.sku = ?""", line, request, CARTONS, CARTONS, sku);
        if (lines != 1) {
            throw new IllegalArgumentException("SKU " + sku + " has no design snapshot or no active carton");
        }
        jdbc.update("""
                UPDATE ordering.pricing_request SET status = 'AWAITING_COST', feasibility_confirmed_at = NOW(),
                       feasibility_confirmed_by = ?, fingerprint = encode(sha256(convert_to(?, 'UTF8')), 'hex'),
                       cost_due_at = NOW() + interval '8 hours'
                 WHERE id = ?""", by, request.toString(), request);
        jdbc.update("UPDATE ordering.pricing_request SET status = 'COSTED', costed_at = NOW(), costed_by = ? "
                + "WHERE id = ?", by, request);
        return request;
    }

    /**
     * The cost of {@code sku} in pricing request {@code requestId} (V20270421000300): one break at 1 carton of
     * {@code unitCost}, entered now by {@code enteredBy} and valid for a year, written as
     * rows in its own transaction. The request must be COSTED or QUOTED when that transaction commits
     * ({@code tg_sku_cost_sheet_request_line}) and have no cost of {@code sku} yet; costing a request through the domain
     * is {@link PricingRequests#costed}. Its id.
     */
    public static UUID coverRequest(JdbcTemplate jdbc, TransactionTemplate tx, UUID requestId, String sku,
                                    long unitCost, UUID enteredBy) {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            int written = jdbc.update("""
                    INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from,
                        valid_until, origin, entered_by, entered_at, version, created_at, pricing_request_id)
                    SELECT ?, c.id, c.sku, c.customer_id, 'ACTIVE', (NOW() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date,
                           (NOW() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date + 365, 'ENTERED', ?, NOW(), 0, NOW(), r.id
                      FROM product.customer_skus c, ordering.pricing_request r
                     WHERE c.sku = ? AND r.id = ?""", id, enteredBy, sku, requestId);
            if (written != 1) {
                throw new IllegalArgumentException("no SKU " + sku + " or no pricing request " + requestId);
            }
            jdbc.update("INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost) VALUES (?, 1, ?)",
                    id, unitCost);
            jdbc.update("INSERT INTO ordering.sku_cost_sheet_change (id, cost_sheet_id, sku, action, changed_by, "
                    + "changed_at, created_at) VALUES (?, ?, ?, 'ENTERED', ?, NOW(), NOW())", Identifiers.newId(), id,
                    sku, enteredBy);
        });
        return id;
    }

    /**
     * The cost in force of {@code sku} in pricing request {@code requestId} extended to {@code validFrom} ..
     * {@code validUntil} (V20270421000300): an EXTENDED sheet with the same break, superseding it - the one way a
     * request's sheet is superseded since the route change went (owner 20/12). An extension ends after its source
     * ({@code tg_sku_cost_sheet_extension_later}). Its id.
     */
    public static UUID extend(JdbcTemplate jdbc, TransactionTemplate tx, UUID requestId, String sku, UUID enteredBy,
                              LocalDate validFrom, LocalDate validUntil) {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            UUID previous = jdbc.queryForObject("SELECT id FROM ordering.sku_cost_sheet WHERE pricing_request_id = ? "
                    + "AND sku = ? AND status = 'ACTIVE' FOR UPDATE", UUID.class, requestId, sku);
            jdbc.update("""
                    INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from,
                        valid_until, origin, source_sheet_id, entered_by, entered_at, version, created_at,
                        pricing_request_id)
                    SELECT ?, s.customer_sku_id, s.sku, s.customer_id, 'ACTIVE', ?, ?, 'EXTENDED', s.id, ?,
                           at.entered, 0, at.entered, s.pricing_request_id
                      FROM ordering.sku_cost_sheet s
                     CROSS JOIN (SELECT CASE WHEN ?::date >= (NOW() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date THEN NOW()
                                             ELSE ?::date::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh' END AS entered) at
                     WHERE s.id = ?""", id, validFrom, validUntil, enteredBy, validUntil, validFrom, previous);
            jdbc.update("INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost) "
                    + "SELECT ?, min_cartons, unit_cost FROM ordering.sku_cost_break WHERE cost_sheet_id = ?", id, previous);
            jdbc.update("UPDATE ordering.sku_cost_sheet SET status = 'SUPERSEDED', superseded_at = NOW(), "
                    + "superseded_by_id = ?, version = version + 1 WHERE id = ?", id, previous);
            jdbc.update("INSERT INTO ordering.sku_cost_sheet_change (id, cost_sheet_id, sku, action, changed_by, "
                    + "changed_at, created_at) VALUES (?, ?, ?, 'EXTENDED', ?, NOW(), NOW())", Identifiers.newId(),
                    id, sku, enteredBy);
        });
        return id;
    }

    /**
     * The cost in force of {@code sku} in pricing request {@code requestId} lapsed, as the clock would leave it: its
     * window and entry moved {@code days} back, so it ended yesterday. Nothing of the application shortens a sheet, so
     * the triggers are off for this one statement ({@code session_replication_role = replica}, as the upgrade tests do);
     * the CHECK constraints still hold.
     */
    public static void lapse(JdbcTemplate jdbc, TransactionTemplate tx, UUID requestId, String sku) {
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            int moved = jdbc.update("""
                    UPDATE ordering.sku_cost_sheet
                       SET valid_from = (NOW() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date - 30,
                           valid_until = (NOW() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date - 1,
                           entered_at = ((NOW() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date - 30)::timestamp
                                        AT TIME ZONE 'Asia/Ho_Chi_Minh'
                     WHERE pricing_request_id = ? AND sku = ? AND status = 'ACTIVE'""", requestId, sku);
            if (moved != 1) {
                throw new IllegalArgumentException("no cost in force of " + sku + " in request " + requestId);
            }
        });
    }
}
