-- =============================================================================
-- The shipping budget of one carton of an order line (VC-11; HOP-DONG-API §1.9, §2.1): copied at conversion from the
-- quote line as sent, so that a booking can compare the price of a vehicle with the budget share of the goods on it.
-- Only a line ordered in cartons has one. No backfill: an order converted before this change has none, and a load of
-- such orders books without the check (budget status NONE).
-- =============================================================================

ALTER TABLE ordering.order_line
    ADD COLUMN freight_budget_per_carton NUMERIC(19,4),
    ADD CONSTRAINT ck_order_line_freight_budget CHECK (freight_budget_per_carton IS NULL
        OR (cartons IS NOT NULL AND freight_budget_per_carton >= 0));
COMMENT ON COLUMN ordering.order_line.freight_budget_per_carton IS 'VC-11: the shipping budget of one carton of the line, copied at conversion from the quote line as sent (B x carton m3 / quote m3). Null: order from a quote sent before the budget existed, or a carton that could not be measured.';
