-- =============================================================================
-- Review fix 2026-12-01 of the booked price (VC-11; HOP-DONG-API §1.9, §1.10, §1.12): a booking that records no price.
--
-- A trip that is not checked against its budget - none of its cartons has one (NONE), or only some do (PARTIAL: orders
-- of before the change ride along; the coordinator decided on 2026-12-01 that such a trip skips the check like NONE) -
-- booked through an API carrier whose estimate did not come back, books as before with no price. Until now it then
-- recorded nothing, so the freight P&L could not tell it from a load booked before the price was recorded at all. It
-- now records booked_price_source UNAVAILABLE with no price (and no VAT, no approval), its budget status and the
-- threshold read, like any booking:
--   * ck_dispatch_load_booked_price: the booking record is keyed on the source (not the price); a price exactly when
--     the source is not UNAVAILABLE; UNAVAILABLE only for a trip that is not checked (budget status NONE or PARTIAL);
--   * ck_dispatch_load_price_planned: a PLANNED load holds no booking record at all (no source), not only no price;
--   * ck_load_booking_cancellation_price: a cancelled booking keeps its source; UNAVAILABLE with no price.
-- Only widened for rows that exist: every row written before keeps (price IS NULL) = (source IS NULL), which the new
-- checks accept unchanged. Nothing is backfilled.
-- =============================================================================

ALTER TABLE fulfillment.dispatch_load DROP CONSTRAINT ck_dispatch_load_booked_price;
ALTER TABLE fulfillment.dispatch_load ADD CONSTRAINT ck_dispatch_load_booked_price CHECK (
    (booked_price_source IS NULL) = (booked_price_at IS NULL)
    AND (booked_price_source IS NULL) = (freight_budget_status IS NULL)
    AND (booked_price_source IS NULL) = (overrun_threshold_percent IS NULL)
    AND (booked_price IS NULL) = (booked_price_source IS NULL OR booked_price_source = 'UNAVAILABLE')
    AND (booked_price IS NULL OR booked_price >= 0)
    AND (booked_price_vat IS NULL OR (booked_price_source IS NOT DISTINCT FROM 'CARRIER_ESTIMATE'
                                      AND booked_price_vat >= 0))
    AND (booked_price_source IS NULL OR booked_price_source IN ('CARRIER_ESTIMATE', 'DISPATCHER', 'UNAVAILABLE'))
    AND (booked_price_source IS DISTINCT FROM 'UNAVAILABLE' OR freight_budget_status IN ('NONE', 'PARTIAL'))
    AND (freight_budget_status IS NULL OR freight_budget_status IN ('FULL', 'PARTIAL', 'NONE'))
    AND ((freight_budget_status IS NULL OR freight_budget_status = 'NONE') = (freight_budget IS NULL))
    AND (freight_budget IS NULL OR freight_budget >= 0)
    AND (overrun_review_id IS NULL OR booked_price IS NOT NULL));

ALTER TABLE fulfillment.dispatch_load DROP CONSTRAINT ck_dispatch_load_price_planned;
ALTER TABLE fulfillment.dispatch_load ADD CONSTRAINT ck_dispatch_load_price_planned
    CHECK (status <> 'PLANNED' OR booked_price_source IS NULL);

ALTER TABLE fulfillment.load_booking_cancellation DROP CONSTRAINT ck_load_booking_cancellation_price;
ALTER TABLE fulfillment.load_booking_cancellation ADD CONSTRAINT ck_load_booking_cancellation_price CHECK (
    (booked_price IS NULL) = (booked_price_source IS NULL OR booked_price_source = 'UNAVAILABLE')
    AND (booked_price IS NULL OR booked_price >= 0)
    AND (booked_price_source IS NULL OR booked_price_source IN ('CARRIER_ESTIMATE', 'DISPATCHER', 'UNAVAILABLE')));

COMMENT ON COLUMN fulfillment.dispatch_load.booked_price IS 'VC-11: the price the vehicle was booked at, excluding VAT (an API carrier''s estimate of the planned vehicle less its VAT, or the dispatcher''s agreed price). Null: not booked, booked before this change (no source either), or booked with source UNAVAILABLE (an API carrier gave no price for a trip that is not checked).';
COMMENT ON COLUMN fulfillment.dispatch_load.booked_price_source IS 'CARRIER_ESTIMATE, DISPATCHER, or UNAVAILABLE (booked after the change, no price: an API carrier gave none for a trip whose budget is NONE or PARTIAL). Null: not booked, or booked before the price was recorded.';
COMMENT ON COLUMN fulfillment.dispatch_load.freight_budget_status IS 'FULL (checked), PARTIAL (some cartons without a budget: recorded, not checked) or NONE (no budget: not checked).';
