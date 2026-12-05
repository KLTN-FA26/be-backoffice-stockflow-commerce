-- =============================================================================
-- A quote estimated with the vehicle budget before it went still goes out (owner rule: never block the quote flow;
-- review of PR #647). Module: order. A quote waiting for the Sales Manager's price approval on 2026-12-05, or withdrawn
-- and sent again unchanged, holds only an ON_DEMAND BUDGET estimate of exactly its offer - one Sales can no longer
-- make again once the quote waits for approval. The send matches that row as it did before the change and keeps a SENT
-- DISTANCE row copied from it: its lines and the fee sent, without the vehicle budget's columns. A BUDGET row written
-- before the fee by distance (2026-12-03) said nothing of that fee, so neither can its SENT copy.
--
--   ck_quote_shipping_estimate_budget_shape   a DISTANCE row says its fee by distance (freight_status) when it is asked
--                          on demand; a SENT one copies what the estimate it matched said, nothing included.
--
-- No row changes. Checked adversarially by tools/db/qa/99_drop_vehicle_budget.sql (D12, D13).
-- =============================================================================

ALTER TABLE ordering.quote_shipping_estimate
    DROP CONSTRAINT ck_quote_shipping_estimate_budget_shape,
    ADD CONSTRAINT ck_quote_shipping_estimate_budget_shape CHECK (
        (method = 'VEHICLES' AND origin_warehouse_id IS NULL AND route_kind IS NULL AND contingency_percent IS NULL
         AND status IS NULL AND estimated_cost IS NULL AND budget IS NULL AND batches IS NULL AND line_budgets IS NULL
         AND shipping_fee IS NULL AND surcharges IS NULL)
        OR (method = 'BUDGET' AND origin_warehouse_id IS NOT NULL
            AND route_kind IS NOT NULL AND route_kind IN ('INTRA_PROVINCE', 'INTER_PROVINCE', 'PROVINCE_ONLY', 'UNKNOWN')
            AND contingency_percent IS NOT NULL AND contingency_percent BETWEEN 0 AND 100
            AND status IS NOT NULL AND status IN ('PRICED', 'NOT_PRICED')
            AND batches IS NOT NULL AND jsonb_typeof(batches) = 'array'
            AND line_budgets IS NOT NULL AND jsonb_typeof(line_budgets) = 'array')
        OR (method = 'DISTANCE' AND origin_warehouse_id IS NOT NULL
            AND route_kind IS NULL AND contingency_percent IS NULL AND status IS NULL AND not_priced_reason IS NULL
            AND estimated_cost IS NULL AND budget IS NULL AND batches IS NULL
            AND line_budgets IS NOT NULL AND jsonb_typeof(line_budgets) = 'array'
            AND (freight_status IS NOT NULL OR kind = 'SENT')));
