-- =============================================================================
-- The shipping budget estimate of a quote (shipping fee plan 2026-12-01, VC-3, VC-4, VC-5, VC-14; HOP-DONG-API §1.3 -
-- §1.5, §1.8, §2.2), on the same append-only table as the vehicle estimate it replaces as what a quote is sent with.
--
--   method                 VEHICLES: the estimate of role screens wave 2 (vehicles of the whole quote and of one even
--                          batch), every row before this file; BUDGET: one estimate per delivery batch priced from the
--                          carrier (Ahamove) or the rental price, and the budget
--   origin_warehouse_id    the route the budget was priced on (VC-9) ...
--   delivery_province_code ... to this province; the delivery address id is carried by lines_fingerprint (v2) only, as
--                          an ON DELETE SET NULL would be an UPDATE the append-only trigger refuses
--   route_kind             INTRA_PROVINCE, INTER_PROVINCE, or PROVINCE_ONLY (a draft priced by province, no address)
--   contingency_percent    the contingency in force, snapshotted (VC-4, VC-14)
--   status                 PRICED, or NOT_PRICED with not_priced_reason (no budget: Sales type the surcharges)
--   estimated_cost         sum over the batches of vehicles x price excl. VAT (4 dp); budget = it x (1 + c%), whole VND
--   batches, line_budgets  the per-batch answer and the per-line budget and suggestion (camelCase JSON written by
--                          QuoteShippingEstimateService)
--   shipping_fee,          on the SENT row of a budget only: the fee line sent and each line's surcharge (VC-2: the
--   surcharges             difference from the budget is shown and kept, never refused)
--
-- Existing rows become method VEHICLES by the default and stay valid. A BUDGET row has no whole vehicles, so the
-- on-demand rule now asks for them only of a VEHICLES row.
-- =============================================================================

ALTER TABLE ordering.quote_shipping_estimate
    ADD COLUMN method                 VARCHAR(16)  NOT NULL DEFAULT 'VEHICLES',
    ADD COLUMN origin_warehouse_id    UUID,
    ADD COLUMN delivery_province_code VARCHAR(20),
    ADD COLUMN route_kind             VARCHAR(16),
    ADD COLUMN contingency_percent    NUMERIC(5,2),
    ADD COLUMN status                 VARCHAR(16),
    ADD COLUMN not_priced_reason      VARCHAR(32),
    ADD COLUMN estimated_cost         NUMERIC(19,4),
    ADD COLUMN budget                 NUMERIC(19,4),
    ADD COLUMN batches                JSONB,
    ADD COLUMN line_budgets           JSONB,
    ADD COLUMN shipping_fee           NUMERIC(19,4),
    ADD COLUMN surcharges             JSONB,
    ADD CONSTRAINT fk_quote_shipping_estimate_origin FOREIGN KEY (origin_warehouse_id) REFERENCES warehouse.warehouse (id),
    ADD CONSTRAINT ck_quote_shipping_estimate_method CHECK (method IN ('VEHICLES', 'BUDGET')),
    ADD CONSTRAINT ck_quote_shipping_estimate_budget_shape CHECK (
        (method = 'VEHICLES' AND origin_warehouse_id IS NULL AND route_kind IS NULL AND contingency_percent IS NULL
         AND status IS NULL AND estimated_cost IS NULL AND budget IS NULL AND batches IS NULL AND line_budgets IS NULL
         AND shipping_fee IS NULL AND surcharges IS NULL)
        OR (method = 'BUDGET' AND origin_warehouse_id IS NOT NULL
            AND route_kind IS NOT NULL AND route_kind IN ('INTRA_PROVINCE', 'INTER_PROVINCE', 'PROVINCE_ONLY')
            AND contingency_percent IS NOT NULL AND contingency_percent BETWEEN 0 AND 100
            AND status IS NOT NULL AND status IN ('PRICED', 'NOT_PRICED')
            AND batches IS NOT NULL AND jsonb_typeof(batches) = 'array'
            AND line_budgets IS NOT NULL AND jsonb_typeof(line_budgets) = 'array')),
    ADD CONSTRAINT ck_quote_shipping_estimate_priced CHECK (
        (status IS DISTINCT FROM 'PRICED' OR (estimated_cost IS NOT NULL AND estimated_cost >= 0
                                               AND budget IS NOT NULL AND budget >= 0 AND budget = trunc(budget)
                                               AND not_priced_reason IS NULL))
        AND (status IS DISTINCT FROM 'NOT_PRICED' OR (budget IS NULL AND estimated_cost IS NULL
                                                       AND not_priced_reason IS NOT NULL))
        AND (not_priced_reason IS NULL OR not_priced_reason IN ('NOTHING_ESTIMABLE', 'NO_VEHICLE_TYPE',
             'TOO_MANY_CARTONS', 'TIMED_OUT', 'NO_PRICED_VEHICLE'))),
    ADD CONSTRAINT ck_quote_shipping_estimate_sent_fee CHECK (
        (kind = 'SENT' AND method = 'BUDGET') = (shipping_fee IS NOT NULL)
        AND (shipping_fee IS NULL) = (surcharges IS NULL)
        AND (shipping_fee IS NULL OR (shipping_fee >= 0 AND shipping_fee = trunc(shipping_fee)
                                      AND jsonb_typeof(surcharges) = 'array')));
ALTER TABLE ordering.quote_shipping_estimate DROP CONSTRAINT ck_quote_shipping_estimate_on_demand;
ALTER TABLE ordering.quote_shipping_estimate ADD CONSTRAINT ck_quote_shipping_estimate_on_demand
    CHECK (kind <> 'ON_DEMAND' OR method = 'BUDGET' OR whole_vehicles IS NOT NULL);
CREATE INDEX ix_quote_shipping_estimate_fingerprint
    ON ordering.quote_shipping_estimate (quote_id, kind, method, lines_fingerprint, computed_at DESC);

COMMENT ON COLUMN ordering.quote_shipping_estimate.method IS 'VEHICLES: the vehicle estimate of role screens wave 2 (every row written before the budget). BUDGET: the per-batch budget estimate of VC-4/VC-5, what a quote is sent with.';
COMMENT ON COLUMN ordering.quote_shipping_estimate.contingency_percent IS 'VC-4, VC-14: the contingency in force when the budget was estimated, snapshotted.';
COMMENT ON COLUMN ordering.quote_shipping_estimate.budget IS 'VC-4: sum of the batches (vehicles x price excl. VAT) x (1 + contingency), whole VND; NULL when NOT_PRICED.';
COMMENT ON COLUMN ordering.quote_shipping_estimate.shipping_fee IS 'VC-2, KE-HOACH A.4: the SHIPPING_FEE amount the revision was sent with (SENT BUDGET rows only), beside surcharges.';
