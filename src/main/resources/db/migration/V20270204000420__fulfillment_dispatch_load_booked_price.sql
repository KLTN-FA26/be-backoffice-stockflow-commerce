-- =============================================================================
-- The price a load's vehicle was booked at, and the trip budget it was checked against (VC-11, VC-12; HOP-DONG-API
-- §1.9, §1.10, §2.3). Before this the booking price was recorded nowhere. Now a booking records:
--   * booked_price - excluding VAT: an API carrier's estimate of the planned vehicle at booking time less its VAT
--     (booked_price_vat), or the price the dispatcher agreed with a carrier booked by hand (O-8);
--   * freight_budget / freight_budget_status - the trip's budget (the per-carton budgets of the cartons on the vehicle)
--     and whether every carton had one (FULL), some (PARTIAL) or none (NONE: no budget, no check);
--   * overrun_threshold_percent - the threshold read at the check;
--   * overrun_review_id - the approved overrun request that let a price at or above the threshold through.
-- A load with no budget booked through an API carrier whose estimate did not come back books with no price at all, as
-- before this change; the freight P&L counts it as unpriced.
--
-- Every path back to PLANNED (a cancelled booking, the carrier cancelling its order) clears the price, which the
-- booking history keeps (load_booking_cancellation gains the price, its source and the budget):
-- ck_dispatch_load_price_planned is the second statement of DispatchLoad#cancelBooking. No backfill: loads booked or
-- dispatched before this change keep no price ("unpriced" in the P&L).
-- =============================================================================

ALTER TABLE fulfillment.dispatch_load
    ADD COLUMN booked_price              NUMERIC(19,4),
    ADD COLUMN booked_price_vat          NUMERIC(19,4),
    ADD COLUMN booked_price_source       VARCHAR(24),
    ADD COLUMN booked_price_at           TIMESTAMPTZ,
    ADD COLUMN freight_budget            NUMERIC(19,4),
    ADD COLUMN freight_budget_status     VARCHAR(8),
    ADD COLUMN overrun_threshold_percent NUMERIC(5,2),
    ADD COLUMN overrun_review_id         UUID,
    ADD CONSTRAINT fk_dispatch_load_overrun_review FOREIGN KEY (overrun_review_id)
        REFERENCES fulfillment.freight_overrun_review (id),
    ADD CONSTRAINT ck_dispatch_load_booked_price CHECK (
        (booked_price IS NULL) = (booked_price_source IS NULL)
        AND (booked_price IS NULL) = (booked_price_at IS NULL)
        AND (booked_price IS NULL) = (freight_budget_status IS NULL)
        AND (booked_price IS NULL) = (overrun_threshold_percent IS NULL)
        AND (booked_price IS NULL OR booked_price >= 0)
        AND (booked_price_vat IS NULL OR (booked_price_source IS NOT DISTINCT FROM 'CARRIER_ESTIMATE'
                                          AND booked_price_vat >= 0))
        AND (booked_price_source IS NULL OR booked_price_source IN ('CARRIER_ESTIMATE', 'DISPATCHER'))
        AND (freight_budget_status IS NULL OR freight_budget_status IN ('FULL', 'PARTIAL', 'NONE'))
        AND ((freight_budget_status IS NULL OR freight_budget_status = 'NONE') = (freight_budget IS NULL))
        AND (freight_budget IS NULL OR freight_budget >= 0)
        AND (overrun_review_id IS NULL OR booked_price IS NOT NULL)),
    ADD CONSTRAINT ck_dispatch_load_price_planned CHECK (status <> 'PLANNED' OR booked_price IS NULL);

ALTER TABLE fulfillment.load_booking_cancellation
    ADD COLUMN booked_price        NUMERIC(19,4),
    ADD COLUMN booked_price_source VARCHAR(24),
    ADD COLUMN freight_budget      NUMERIC(19,4),
    ADD CONSTRAINT ck_load_booking_cancellation_price CHECK ((booked_price IS NULL) = (booked_price_source IS NULL)
        AND (booked_price IS NULL OR booked_price >= 0));
CREATE INDEX ix_dispatch_load_dispatched_at ON fulfillment.dispatch_load (dispatched_at) WHERE status = 'DISPATCHED';
CREATE INDEX ix_dispatch_load_overrun_review ON fulfillment.dispatch_load (overrun_review_id)
    WHERE overrun_review_id IS NOT NULL;

COMMENT ON COLUMN fulfillment.dispatch_load.booked_price IS 'VC-11: the price the vehicle was booked at, excluding VAT (an API carrier''s estimate of the planned vehicle less its VAT, or the dispatcher''s agreed price). Null: not booked, booked before this change, or an API booking of a load with no budget whose estimate did not come back.';
COMMENT ON COLUMN fulfillment.dispatch_load.booked_price_vat IS 'VC-11: the VAT of an API carrier''s estimate (vat_fee); null for a price typed by the dispatcher (taken excluding VAT, O-8).';
COMMENT ON COLUMN fulfillment.dispatch_load.booked_price_source IS 'CARRIER_ESTIMATE or DISPATCHER.';
COMMENT ON COLUMN fulfillment.dispatch_load.freight_budget IS 'VC-11: the trip''s budget at booking: the per-carton budgets of the cartons on the vehicle, summed and rounded once. Null when no carton had one (status NONE).';
COMMENT ON COLUMN fulfillment.dispatch_load.freight_budget_status IS 'FULL, PARTIAL (cartons without a budget counted 0, O-9) or NONE (no budget: the check was skipped).';
COMMENT ON COLUMN fulfillment.dispatch_load.overrun_threshold_percent IS 'VC-12, VC-14: the overrun threshold read at booking.';
COMMENT ON COLUMN fulfillment.dispatch_load.overrun_review_id IS 'VC-12: the approved overrun request that let this price through; null when it was under the threshold or had no budget.';
COMMENT ON COLUMN fulfillment.load_booking_cancellation.booked_price IS 'VC-11: the price of the booking taken off, excluding VAT, as the load had it.';
COMMENT ON COLUMN fulfillment.load_booking_cancellation.freight_budget IS 'VC-11: the trip''s budget the cancelled booking was checked against.';
