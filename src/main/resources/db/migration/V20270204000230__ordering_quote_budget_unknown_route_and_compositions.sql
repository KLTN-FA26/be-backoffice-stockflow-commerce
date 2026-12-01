-- =============================================================================
-- Review fix 2026-12-01 of the quote shipping budget (HOP-DONG-API §1.3, §2.2). Two values the budget rows may now hold:
--
--   route_kind UNKNOWN            the quote has a delivery address but no carrier with a booking API picks up at the
--                                 origin warehouse, so the pickup's province - and whether the route stays within one
--                                 province - is not on record. It used to be written INTER_PROVINCE, which claimed a
--                                 fact nobody knew (the rental price is used either way, reason NO_API_CARRIER or
--                                 NO_PICKUP_POINT).
--   not_priced_reason             a /budget call plans at most a few distinct batch compositions (config, default 6),
--     TOO_MANY_COMPOSITIONS       so one salesperson cannot hold the shared estimator pool; the batches past the cap are
--                                 not planned and the estimate is NOT_PRICED with this reason.
--
-- Both checks are only widened: every existing row stays valid, nothing is backfilled (the table is append-only).
-- =============================================================================

ALTER TABLE ordering.quote_shipping_estimate DROP CONSTRAINT ck_quote_shipping_estimate_budget_shape;
ALTER TABLE ordering.quote_shipping_estimate ADD CONSTRAINT ck_quote_shipping_estimate_budget_shape CHECK (
    (method = 'VEHICLES' AND origin_warehouse_id IS NULL AND route_kind IS NULL AND contingency_percent IS NULL
     AND status IS NULL AND estimated_cost IS NULL AND budget IS NULL AND batches IS NULL AND line_budgets IS NULL
     AND shipping_fee IS NULL AND surcharges IS NULL)
    OR (method = 'BUDGET' AND origin_warehouse_id IS NOT NULL
        AND route_kind IS NOT NULL AND route_kind IN ('INTRA_PROVINCE', 'INTER_PROVINCE', 'PROVINCE_ONLY', 'UNKNOWN')
        AND contingency_percent IS NOT NULL AND contingency_percent BETWEEN 0 AND 100
        AND status IS NOT NULL AND status IN ('PRICED', 'NOT_PRICED')
        AND batches IS NOT NULL AND jsonb_typeof(batches) = 'array'
        AND line_budgets IS NOT NULL AND jsonb_typeof(line_budgets) = 'array'));

ALTER TABLE ordering.quote_shipping_estimate DROP CONSTRAINT ck_quote_shipping_estimate_priced;
ALTER TABLE ordering.quote_shipping_estimate ADD CONSTRAINT ck_quote_shipping_estimate_priced CHECK (
    (status IS DISTINCT FROM 'PRICED' OR (estimated_cost IS NOT NULL AND estimated_cost >= 0
                                           AND budget IS NOT NULL AND budget >= 0 AND budget = trunc(budget)
                                           AND not_priced_reason IS NULL))
    AND (status IS DISTINCT FROM 'NOT_PRICED' OR (budget IS NULL AND estimated_cost IS NULL
                                                   AND not_priced_reason IS NOT NULL))
    AND (not_priced_reason IS NULL OR not_priced_reason IN ('NOTHING_ESTIMABLE', 'NO_VEHICLE_TYPE',
         'TOO_MANY_CARTONS', 'TIMED_OUT', 'NO_PRICED_VEHICLE', 'TOO_MANY_COMPOSITIONS')));

COMMENT ON COLUMN ordering.quote_shipping_estimate.route_kind IS 'BUDGET rows: INTRA_PROVINCE, INTER_PROVINCE, PROVINCE_ONLY (a draft priced by province, no address) or UNKNOWN (an address, but no API carrier pickup point at the origin warehouse: the pickup province is not on record).';
