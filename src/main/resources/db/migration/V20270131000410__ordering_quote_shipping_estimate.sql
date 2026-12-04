-- =============================================================================
-- Role screens wave 2, SE (HOP-DONG-API-2 §C5): the Sales shipping estimate of a quote - how many cartons, m³ and kg its
-- lines make, and how many vehicles of each of the first active vehicle types they would fill - kept for staff only.
-- The customer never sees it: it is no column of ordering.quote and no part of the offer JSON the customer reads.
--
-- Two kinds of row:
--   ON_DEMAND  Sales asked for the vehicles on an existing quote (POST /quote-shipping-estimates/vehicles with a
--              quoteId): the vehicles are what was asked for, so whole_vehicles is never NULL.
--   SENT       the quote was sent: the figures of the lines sent, and the vehicles copied from the latest ON_DEMAND
--              row of the same revision whose lines_fingerprint matches the lines sent - NULL when Sales sent without
--              asking for them, or after changing the lines. A snapshot never refuses a send.
-- lines_fingerprint is the lowercase hex SHA-256 of the planned batches and the lines sorted by SKU
-- (QuoteShippingEstimateService.fingerprint). per_batch_vehicles is the even split over the planned batches, so only
-- when there are several.
--
-- Append-only: an estimate is a record of what was reckoned; a new one is a new row. Rows leave only with their quote.
-- =============================================================================

CREATE TABLE ordering.quote_shipping_estimate (
    id                       UUID          NOT NULL,
    quote_id                 UUID          NOT NULL,
    revision                 INTEGER       NOT NULL,
    kind                     VARCHAR(16)   NOT NULL,
    lines_fingerprint        CHAR(64)      NOT NULL,
    planned_delivery_batches SMALLINT      NOT NULL,
    cartons                  INTEGER       NOT NULL,
    volume_m3                NUMERIC(12,3) NOT NULL,
    weight_kg                NUMERIC(12,1) NOT NULL,
    missing                  JSONB         NOT NULL DEFAULT '[]'::jsonb,
    whole_vehicles           JSONB,
    per_batch_vehicles       JSONB,
    computed_by              UUID          NOT NULL,
    computed_at              TIMESTAMPTZ   NOT NULL,
    created_at               TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_quote_shipping_estimate PRIMARY KEY (id),
    CONSTRAINT ck_quote_shipping_estimate_kind CHECK (kind IN ('ON_DEMAND', 'SENT')),
    CONSTRAINT ck_quote_shipping_estimate_batches CHECK (planned_delivery_batches BETWEEN 1 AND 20),
    CONSTRAINT ck_quote_shipping_estimate_cartons CHECK (cartons >= 0),
    CONSTRAINT ck_quote_shipping_estimate_volume CHECK (volume_m3 >= 0),
    CONSTRAINT ck_quote_shipping_estimate_weight CHECK (weight_kg >= 0),
    CONSTRAINT ck_quote_shipping_estimate_on_demand CHECK (kind <> 'ON_DEMAND' OR whole_vehicles IS NOT NULL),
    CONSTRAINT ck_quote_shipping_estimate_per_batch CHECK (per_batch_vehicles IS NULL OR planned_delivery_batches > 1),
    CONSTRAINT fk_quote_shipping_estimate_quote FOREIGN KEY (quote_id) REFERENCES ordering.quote (id)
        ON DELETE CASCADE,
    CONSTRAINT fk_quote_shipping_estimate_computed_by FOREIGN KEY (computed_by) REFERENCES identity.app_user (id)
);
CREATE INDEX ix_quote_shipping_estimate_quote ON ordering.quote_shipping_estimate (quote_id, kind, computed_at DESC);

CREATE TRIGGER tg_quote_shipping_estimate_append_only BEFORE DELETE OR UPDATE ON ordering.quote_shipping_estimate
    FOR EACH ROW EXECUTE FUNCTION platform.append_only('ordering.quote', 'quote_id');

COMMENT ON TABLE ordering.quote_shipping_estimate IS
    'HOP-DONG-API-2 SE: the Sales shipping estimate of a quote, asked on demand or kept when a revision was sent. Staff '
    'only, never shown to the customer. Append-only.';
