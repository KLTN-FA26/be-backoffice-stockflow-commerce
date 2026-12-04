-- =============================================================================
-- The shipping fee by distance band x m3 on a quote (pricing plan 2026-12-03 section 2; owner decisions Q1, Q2, Q3).
-- Module: order.
--
-- A quote's budget estimate (method BUDGET of ordering.quote_shipping_estimate) now also prices its delivery batches
-- under the shipping fee policy in force (V20270303000300): per batch the m3, the distance band and the fee. That is the
-- shipping fee the quote suggests and the customer reads; the vehicle budget beside it stays a staff figure for profit
-- and loss (Q2). The row is append-only, so what it priced with is kept as it was:
--
--   freight_policy_id,     the policy version priced with; a later version changes nothing kept. The pair is a
--   freight_policy_version foreign key to the policy, so the number cannot name another version than the id.
--   freight_status         ROAD (Goong's road distance), BAND_BY_HAND (no distance: Sales chose the band), or why
--                          nothing was priced: NO_ORIGIN, NO_DESTINATION, UNAVAILABLE (no distance and no band chosen),
--                          NOTHING_ESTIMABLE (a batch with no carton that can be measured)
--   freight_km             the road distance priced, km to one decimal; ROAD only
--   freight_band_code      the band priced; priced rows only
--   freight_batches        per batch: batchNo, volumeM3, dropFee, volumeFee, extraKmFee, subtotal, minimumApplied, fee
--                          (camelCase JSON written by QuoteShippingBudgetService), one element per planned batch
--   freight_fee            the sum of the batches' fees, whole VND excl. VAT; priced rows only
--
-- All null on a VEHICLES row and on every row written before this file (nothing to backfill: such a row priced
-- nothing by distance). A SENT row copies its ON_DEMAND row's figures. The send checks the version is still the one in
-- force (QUOTE_SHIPPING_ESTIMATE_STALE otherwise): a quote goes out priced under the policy of its day.
-- =============================================================================

ALTER TABLE ordering.freight_distance_policy
    ADD CONSTRAINT uk_freight_distance_policy_id_version UNIQUE (id, version_no);

ALTER TABLE ordering.quote_shipping_estimate
    ADD COLUMN freight_policy_id      UUID,
    ADD COLUMN freight_policy_version INTEGER,
    ADD COLUMN freight_status         VARCHAR(20),
    ADD COLUMN freight_km             NUMERIC(6,1),
    ADD COLUMN freight_band_code      VARCHAR(10),
    ADD COLUMN freight_batches        JSONB,
    ADD COLUMN freight_fee            NUMERIC(19,4),
    ADD CONSTRAINT fk_quote_shipping_estimate_freight_policy FOREIGN KEY (freight_policy_id, freight_policy_version)
        REFERENCES ordering.freight_distance_policy (id, version_no),
    ADD CONSTRAINT ck_quote_shipping_estimate_freight_status CHECK (freight_status IS NULL OR freight_status IN
        ('ROAD', 'BAND_BY_HAND', 'NO_ORIGIN', 'NO_DESTINATION', 'UNAVAILABLE', 'NOTHING_ESTIMABLE')),
    -- Only a budget row prices by distance, and it names the version it read whenever it says anything.
    ADD CONSTRAINT ck_quote_shipping_estimate_freight_shape CHECK (
        (freight_status IS NULL AND freight_policy_id IS NULL AND freight_policy_version IS NULL AND freight_km IS NULL
            AND freight_band_code IS NULL AND freight_batches IS NULL AND freight_fee IS NULL)
        OR (method = 'BUDGET' AND freight_policy_id IS NOT NULL AND freight_policy_version IS NOT NULL)),
    -- Priced (ROAD or BAND_BY_HAND): the band, every batch and the fee; a distance exactly when it was the road's.
    ADD CONSTRAINT ck_quote_shipping_estimate_freight_priced CHECK (freight_status IS NULL OR (
        (freight_status IN ('ROAD', 'BAND_BY_HAND')) = (freight_fee IS NOT NULL)
        AND (freight_fee IS NOT NULL) = (freight_band_code IS NOT NULL)
        AND (freight_fee IS NOT NULL) = (freight_batches IS NOT NULL)
        AND (freight_status = 'ROAD') = (freight_km IS NOT NULL))),
    ADD CONSTRAINT ck_quote_shipping_estimate_freight_figures CHECK (
        (freight_km IS NULL OR freight_km >= 0)
        AND (freight_fee IS NULL OR (freight_fee >= 0 AND freight_fee = trunc(freight_fee)))
        AND (freight_band_code IS NULL OR freight_band_code ~ '^[A-Z0-9]{1,10}$')
        AND (freight_batches IS NULL OR (jsonb_typeof(freight_batches) = 'array'
            AND jsonb_array_length(freight_batches) = planned_delivery_batches)));

CREATE INDEX ix_quote_shipping_estimate_freight_policy ON ordering.quote_shipping_estimate (freight_policy_id)
    WHERE freight_policy_id IS NOT NULL;

COMMENT ON COLUMN ordering.quote_shipping_estimate.freight_policy_id IS 'Pricing plan 2026-12-03 section 2: the shipping fee policy version the batches were priced under (with freight_policy_version); kept so a later version changes nothing sent.';
COMMENT ON COLUMN ordering.quote_shipping_estimate.freight_status IS 'ROAD, BAND_BY_HAND (priced), or why not: NO_ORIGIN, NO_DESTINATION, UNAVAILABLE, NOTHING_ESTIMABLE.';
COMMENT ON COLUMN ordering.quote_shipping_estimate.freight_km IS 'The road distance priced, km to one decimal (Goong''s metres, half up); ROAD only.';
COMMENT ON COLUMN ordering.quote_shipping_estimate.freight_batches IS 'Per planned batch: batchNo, volumeM3, dropFee, volumeFee, extraKmFee, subtotal, minimumApplied, fee - what the customer reads.';
COMMENT ON COLUMN ordering.quote_shipping_estimate.freight_fee IS 'The sum of the batches'' fees, whole VND excl. VAT: the shipping fee the quote suggests (Sales may change it, 14 BR-20).';
