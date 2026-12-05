-- =============================================================================
-- The quote's vehicle budget goes (owner decision 2026-12-05, approved on screenshots). Module: order (and identity for
-- the grant). A quote's shipping estimate keeps the cartons per batch and the shipping fee by distance band x m3
-- (V20270303000500); it no longer plans vehicles, prices them, adds a contingency, nor gives each line a budget per
-- carton. The freight P&L, which read that budget, goes with it.
--
--   quote_shipping_estimate.method DISTANCE   the estimate a quote is sent with from now on: the route, the lines and
--                          the fee by distance; every vehicle budget column (route_kind, contingency_percent, status,
--                          not_priced_reason, estimated_cost, budget, batches) null, and a fee status always said
--                          (freight_status, which names the policy version: ck_quote_shipping_estimate_freight_shape).
--                          BUDGET rows already written stay as they are (the table is append-only): a SENT one is still
--                          read for the fee and surcharges it went out with; an ON_DEMAND one never matches a send again
--                          (the send asks for a DISTANCE row), so a quote estimated before is estimated once more.
--   quote_line.freight_budget_per_carton      dropped, with ck_quote_line_freight_budget: the budget of one carton a
--                          send wrote on the line (VC-11). Nothing reads it since the order line lost its own
--                          (V20270206000130).
--   freight_budget_setting, freight_budget_setting_change
--                          dropped: the contingency and its change log were read only by the vehicle budget. The
--                          permission sales-freight-budget-settings stays: the distance policy and the departure points
--                          are under it.
--   reporting-freight-pnl  the permission goes again (V20270306000300 brought it back): the order's freight margin and
--                          the freight P&L report are removed. Every role that held it - system or custom - loses it and
--                          moves its version in this file, so holders lose it at once (CLAUDE.md §5).
--
-- Leftover rows: none is cancelled; the dropped columns and tables held demo values only (VPS data is rebuilt on
-- deploy, QD-1). Checked adversarially by tools/db/qa/99_drop_vehicle_budget.sql.
-- =============================================================================

ALTER TABLE ordering.quote_shipping_estimate
    DROP CONSTRAINT ck_quote_shipping_estimate_method,
    ADD CONSTRAINT ck_quote_shipping_estimate_method CHECK (method IN ('VEHICLES', 'BUDGET', 'DISTANCE')),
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
            AND freight_status IS NOT NULL)),
    DROP CONSTRAINT ck_quote_shipping_estimate_on_demand,
    ADD CONSTRAINT ck_quote_shipping_estimate_on_demand
        CHECK (kind <> 'ON_DEMAND' OR method IN ('BUDGET', 'DISTANCE') OR whole_vehicles IS NOT NULL),
    DROP CONSTRAINT ck_quote_shipping_estimate_sent_fee,
    ADD CONSTRAINT ck_quote_shipping_estimate_sent_fee CHECK (
        (kind = 'SENT' AND method IN ('BUDGET', 'DISTANCE')) = (shipping_fee IS NOT NULL)
        AND (shipping_fee IS NULL) = (surcharges IS NULL)
        AND (shipping_fee IS NULL OR (shipping_fee >= 0 AND shipping_fee = trunc(shipping_fee)
                                      AND jsonb_typeof(surcharges) = 'array'))),
    -- Only a row of an offer's estimate prices by distance, and it names the version it read whenever it says anything.
    DROP CONSTRAINT ck_quote_shipping_estimate_freight_shape,
    ADD CONSTRAINT ck_quote_shipping_estimate_freight_shape CHECK (
        (freight_status IS NULL AND freight_policy_id IS NULL AND freight_policy_version IS NULL AND freight_km IS NULL
            AND freight_band_code IS NULL AND freight_batches IS NULL AND freight_fee IS NULL)
        OR (method IN ('BUDGET', 'DISTANCE') AND freight_policy_id IS NOT NULL AND freight_policy_version IS NOT NULL));

COMMENT ON COLUMN ordering.quote_shipping_estimate.method IS 'VEHICLES (role screens wave 2), BUDGET (the vehicle budget, written until 2026-12-05, history) or DISTANCE (the fee by distance band x m3 a quote is sent with since).';

ALTER TABLE ordering.quote_line DROP COLUMN freight_budget_per_carton;

DROP TABLE ordering.freight_budget_setting_change;
DROP TABLE ordering.freight_budget_setting;

WITH gone AS (
    DELETE FROM identity.role_permission rp
     USING identity.permission p
     WHERE rp.permission_id = p.id
       AND p.resource = 'reporting-freight-pnl'
    RETURNING rp.role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM gone);

DELETE FROM identity.permission WHERE resource = 'reporting-freight-pnl';
