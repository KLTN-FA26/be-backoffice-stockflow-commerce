package com.stockflow.support;

import com.stockflow.common.id.Identifiers;
import jakarta.persistence.EntityManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.UUID;

/**
 * A cost sheet in force for a SKU a test created (ADR-0021; B2.1): one break from 1 carton - so every carton count
 * reads it - entered today by a staff user and valid for a year, superseding the SKU's sheet in force if it has one.
 * What a quote test about something else needs once sending asks for a cost (B2.3): every demo SKU already has one
 * (V20270420000500); a SKU issued by {@link CustomerSkuRows} has none until this gives it one.
 *
 * <p>Written as rows, the way {@code CostSheetService.enter} leaves them (the sheet, its break, its history; the old
 * sheet SUPERSEDED in the same transaction): entering one through the service is {@code CostSheetIntegrationTest}'s
 * subject.</p>
 */
public final class CostSheetRows {

    /** The unit cost {@link #cover(JdbcTemplate, TransactionTemplate, EntityManager, String)} gives: 1,000 VND. */
    public static final long UNIT_COST = 1_000;

    private CostSheetRows() {
    }

    /** A sheet of {@value #UNIT_COST} VND per unit from 1 carton for {@code sku}; its id. */
    public static UUID cover(JdbcTemplate jdbc, TransactionTemplate tx, EntityManager em, String sku) {
        return cover(jdbc, tx, em, sku, UNIT_COST);
    }

    /** A sheet of {@code unitCost} VND per unit from 1 carton for {@code sku}; its id. */
    public static UUID cover(JdbcTemplate jdbc, TransactionTemplate tx, EntityManager em, String sku, long unitCost) {
        UUID accountant = tx.execute(s -> ReferenceRows.user(em));
        return sheet(jdbc, tx, sku, accountant, LocalDate.now(com.stockflow.common.domain.BusinessCalendar.ZONE),
                LocalDate.now(com.stockflow.common.domain.BusinessCalendar.ZONE).plusYears(1),
                new long[][] {{1, unitCost}});
    }

    /**
     * A sheet of {@code sku} with these breaks ({@code {minCartons, unitCost}} each) and validity, entered now by
     * {@code enteredBy}; the SKU's sheet in force, if any, superseded by it. Its id. A sheet whose last day is already
     * past is entered at the start of its first day (Vietnam time), as it would have been then: a sheet ends on or
     * after the day it is entered ({@code ck_sku_cost_sheet_window}).
     */
    public static UUID sheet(JdbcTemplate jdbc, TransactionTemplate tx, String sku, UUID enteredBy, LocalDate validFrom,
                             LocalDate validUntil, long[][] breaks) {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.queryForObject("SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(?, 0))) AS locked",
                    Integer.class, "cost-sheet:" + sku);
            UUID previous = jdbc.query("SELECT id FROM ordering.sku_cost_sheet WHERE sku = ? AND status = 'ACTIVE' "
                    + "AND pricing_request_id IS NULL FOR UPDATE", (rs, i) -> rs.getObject(1, UUID.class), sku).stream().findFirst().orElse(null);
            jdbc.update("""
                    INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from,
                        valid_until, origin, entered_by, entered_at, version, created_at)
                    SELECT ?, c.id, c.sku, c.customer_id, 'ACTIVE', ?, ?, 'ENTERED', ?, at.entered, 0, at.entered
                      FROM product.customer_skus c
                     CROSS JOIN (SELECT CASE WHEN ?::date >= (NOW() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date THEN NOW()
                                             ELSE ?::date::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh' END AS entered) at
                     WHERE c.sku = ?""", id, validFrom, validUntil, enteredBy, validUntil, validFrom, sku);
            for (long[] b : breaks) {
                jdbc.update("INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost) "
                        + "VALUES (?, ?, ?)", id, (int) b[0], b[1]);
            }
            jdbc.update("INSERT INTO ordering.sku_cost_sheet_change (id, cost_sheet_id, sku, action, changed_by, "
                    + "changed_at, created_at) VALUES (?, ?, ?, 'ENTERED', ?, NOW(), NOW())", Identifiers.newId(), id,
                    sku, enteredBy);
            if (previous != null) {
                jdbc.update("UPDATE ordering.sku_cost_sheet SET status = 'SUPERSEDED', superseded_at = NOW(), "
                        + "superseded_by_id = ?, version = version + 1 WHERE id = ?", id, previous);
                jdbc.update("INSERT INTO ordering.sku_cost_sheet_change (id, cost_sheet_id, sku, action, changed_by, "
                        + "changed_at, created_at) VALUES (?, ?, ?, 'SUPERSEDED', ?, NOW(), NOW())",
                        Identifiers.newId(), previous, sku, enteredBy);
            }
        });
        return id;
    }

    /**
     * The cost of {@code sku} in pricing request {@code requestId} (V20270421000300): one break at 1 carton of
     * {@code unitCost}, on the request's current route, entered now by {@code enteredBy} and valid for a year, written as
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
                        valid_until, origin, entered_by, entered_at, version, created_at, pricing_request_id,
                        pricing_request_route_id)
                    SELECT ?, c.id, c.sku, c.customer_id, 'ACTIVE', (NOW() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date,
                           (NOW() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date + 365, 'ENTERED', ?, NOW(), 0, NOW(), r.id,
                           r.current_route_id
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
}
