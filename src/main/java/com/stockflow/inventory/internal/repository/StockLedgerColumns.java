package com.stockflow.inventory.internal.repository;

/**
 * The one statement of how a stock ledger line counts into the stock summary (kltn-docs 20 §4.7; role screens R-1), as
 * SQL shared by the totals ({@link StockLedgerTotalsAdapter}) and the lines behind them
 * ({@link StockLedgerLineSearch}): written twice, the drill-down could list a line in a column the totals did not put
 * it in.
 *
 * <p>A line is one whole carton and keeps no quantity (ADR-0011): its units are the {@code nominal_qty} of the carton it
 * names. Each line is read as two signed sides - {@code +units} for the warehouse of {@code to_location_code},
 * {@code -units} for the warehouse of {@code from_location_code} - a side dropped when the other end is in the same
 * warehouse (or there is none). That is {@code delta_W = units × ([to in W] − [from in W])} without a row per
 * warehouse, and it is why moves inside a warehouse - putaway, carton moves, status changes, picks to the staging
 * area, a put-back from staging - vanish without being named. Each side then takes the column of its kind and sign:</p>
 * <ul>
 *   <li>in: RECEIVED ({@code RECEIPT} of a {@code GOODS_RECEIPT_LINE}), RETURNED ({@code RECEIPT} of a
 *       {@code GOODS_RECEIPT}, {@code ck_stock_movement_return_receipt}), PUT_BACK ({@code PUT_BACK} from no
 *       location), ADJUSTED_IN ({@code ADJUSTMENT}, {@code COUNT_CORRECTION}), else OTHER_IN;</li>
 *   <li>out: PICKED ({@code PICK}), ADJUSTED_OUT ({@code ADJUSTMENT}, {@code COUNT_CORRECTION}), else OTHER_OUT.</li>
 * </ul>
 * <p>"Other" is the historical types of removed flows (transfers, scrap, supplier returns, consumption, returns QC'd
 * loose) and an opening line, so that opening plus the columns is always the closing. The column names are those of
 * {@link com.stockflow.inventory.api.StockLedgerLines.Column}.</p>
 */
final class StockLedgerColumns {

    private StockLedgerColumns() {
    }

    /**
     * The CTEs {@code moved}, {@code sides} and {@code classified} over the ledger lines {@code where} selects (a
     * condition on {@code m}, the {@code inventory.stock_movement} row). A row of {@code classified} is one signed side:
     * the line's own columns, {@code lpn}, {@code quantity} (the carton's units), {@code warehouse} (the prefix, upper
     * case), {@code delta} (signed units) and {@code ledger_column}. The caller appends its SELECT over
     * {@code classified}. Only fixed fragments are concatenated; {@code where} carries bound parameters.
     */
    static String classified(String where) {
        return """
                WITH moved AS (
                    SELECT m.id, m.sku, m.movement_type, m.reference_type, m.reference_id, m.order_id, m.order_number,
                           m.from_location_code, m.to_location_code, m.occurred_at, p.lpn,
                           p.nominal_qty AS quantity,
                           m.from_location_code IS NULL AS from_nowhere,
                           upper(split_part(m.from_location_code, '-', 1)) AS from_warehouse,
                           upper(split_part(m.to_location_code, '-', 1)) AS to_warehouse
                      FROM inventory.stock_movement m
                      JOIN inventory.stock_package p ON p.id = m.stock_package_id
                     WHERE %s
                ), sides AS (
                    SELECT moved.*, to_warehouse AS warehouse, quantity AS delta
                      FROM moved
                     WHERE to_warehouse IS NOT NULL AND to_warehouse IS DISTINCT FROM from_warehouse
                    UNION ALL
                    SELECT moved.*, from_warehouse, -quantity
                      FROM moved
                     WHERE from_warehouse IS NOT NULL AND from_warehouse IS DISTINCT FROM to_warehouse
                ), classified AS (
                    SELECT sides.*,
                           CASE WHEN delta > 0 THEN
                                    CASE WHEN movement_type = 'RECEIPT' AND reference_type = 'GOODS_RECEIPT_LINE'
                                              THEN 'RECEIVED'
                                         WHEN movement_type = 'RECEIPT' AND reference_type = 'GOODS_RECEIPT'
                                              THEN 'RETURNED'
                                         WHEN movement_type = 'PUT_BACK' AND from_nowhere THEN 'PUT_BACK'
                                         WHEN movement_type IN ('ADJUSTMENT', 'COUNT_CORRECTION') THEN 'ADJUSTED_IN'
                                         ELSE 'OTHER_IN' END
                                ELSE
                                    CASE WHEN movement_type = 'PICK' THEN 'PICKED'
                                         WHEN movement_type IN ('ADJUSTMENT', 'COUNT_CORRECTION') THEN 'ADJUSTED_OUT'
                                         ELSE 'OTHER_OUT' END
                           END AS ledger_column
                      FROM sides
                )
                """.formatted(where);
    }
}
