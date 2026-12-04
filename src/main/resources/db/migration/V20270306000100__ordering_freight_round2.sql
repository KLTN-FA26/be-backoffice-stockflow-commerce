-- =============================================================================
-- Shipping fee by distance, audit round 2 (2026-12-03, pricing items 5 and 9). Module: order.
--
-- Item 5: a budget estimate with a line whose carton cannot be measured no longer prices the distance fee on the other
-- lines alone (which left those cartons out of the fee without a word): its freight status is INCOMPLETE, nothing
-- priced, and the SKUs are named from the row's `missing`. ck_quote_shipping_estimate_freight_status admits it; the
-- existing ck_quote_shipping_estimate_freight_priced already keeps it unpriced (only ROAD and BAND_BY_HAND carry a fee).
-- Stated twice: QuoteShippingBudgetService.priceByDistance answers INCOMPLETE whenever a line is unmeasured.
--
-- Item 9: the departure point a distance was asked from.
--   quote_shipping_estimate.freight_origin_key  `lat,lng` (6 decimals) of the warehouse's freight origin when the
--       estimate was made, or `none` when it had none; null on rows written before (not held to it). A send compares
--       it with the origin now (QuoteShippingEstimateService.matching): an origin moved, set or removed since makes the
--       estimate stale, as a policy version replaced does. Only a row that priced by distance names it.
--   freight_origin_change  the change log the one-row-per-warehouse freight_origin does not keep: before (null for
--       the first) and after, who and when. Append-only. Written by FreightDistanceService.setOrigin from now on; the
--       origins set before this file have no history (none was kept).
-- =============================================================================

ALTER TABLE ordering.quote_shipping_estimate
    DROP CONSTRAINT ck_quote_shipping_estimate_freight_status,
    ADD CONSTRAINT ck_quote_shipping_estimate_freight_status CHECK (freight_status IS NULL OR freight_status IN
        ('ROAD', 'BAND_BY_HAND', 'NO_ORIGIN', 'NO_DESTINATION', 'UNAVAILABLE', 'NOTHING_ESTIMABLE', 'INCOMPLETE')),
    ADD COLUMN freight_origin_key VARCHAR(40),
    ADD CONSTRAINT ck_quote_shipping_estimate_freight_origin CHECK (freight_origin_key IS NULL
        OR (freight_status IS NOT NULL
            AND (freight_origin_key = 'none' OR freight_origin_key ~ '^-?[0-9]{1,3}\.[0-9]{6},-?[0-9]{1,3}\.[0-9]{6}$'))),
    -- A road distance needs a departure point: a ROAD row never says there was none.
    ADD CONSTRAINT ck_quote_shipping_estimate_freight_road_origin CHECK (freight_status IS DISTINCT FROM 'ROAD'
        OR freight_origin_key IS NULL OR freight_origin_key <> 'none');

COMMENT ON COLUMN ordering.quote_shipping_estimate.freight_origin_key IS 'Pricing round 2 item 9: the freight origin the distance was asked from, lat,lng at 6 decimals, or none; null on rows before V20270306000100. A send refuses an estimate whose origin moved since (QUOTE_SHIPPING_ESTIMATE_STALE).';

CREATE TABLE ordering.freight_origin_change (
    id               UUID         NOT NULL,
    warehouse_id     UUID         NOT NULL,
    address_before   VARCHAR(500),
    latitude_before  NUMERIC(9,6),
    longitude_before NUMERIC(9,6),
    address_after    VARCHAR(500),
    latitude_after   NUMERIC(9,6) NOT NULL,
    longitude_after  NUMERIC(9,6) NOT NULL,
    changed_by       UUID         NOT NULL,
    changed_at       TIMESTAMPTZ  NOT NULL,
    CONSTRAINT pk_freight_origin_change PRIMARY KEY (id),
    CONSTRAINT fk_freight_origin_change_warehouse FOREIGN KEY (warehouse_id) REFERENCES warehouse.warehouse (id),
    CONSTRAINT fk_freight_origin_change_changed_by FOREIGN KEY (changed_by) REFERENCES identity.app_user (id),
    -- The point before is whole or absent (the first point set has none), the address only beside a point.
    CONSTRAINT ck_freight_origin_change_before CHECK ((latitude_before IS NULL) = (longitude_before IS NULL)
        AND (address_before IS NULL OR latitude_before IS NOT NULL)),
    -- Inside Vietnam, as ck_freight_origin_geo.
    CONSTRAINT ck_freight_origin_change_points CHECK (latitude_after BETWEEN 6 AND 24
        AND longitude_after BETWEEN 102 AND 118
        AND (latitude_before IS NULL OR (latitude_before BETWEEN 6 AND 24 AND longitude_before BETWEEN 102 AND 118))),
    CONSTRAINT ck_freight_origin_change_address CHECK ((address_before IS NULL OR btrim(address_before) <> '')
        AND (address_after IS NULL OR btrim(address_after) <> ''))
);
CREATE INDEX ix_freight_origin_change_warehouse ON ordering.freight_origin_change (warehouse_id, changed_at DESC);
CREATE INDEX ix_freight_origin_change_changed_at ON ordering.freight_origin_change (changed_at DESC, id DESC);
CREATE TRIGGER tg_freight_origin_change_append_only BEFORE DELETE OR UPDATE
    ON ordering.freight_origin_change FOR EACH ROW EXECUTE FUNCTION platform.append_only();

COMMENT ON TABLE ordering.freight_origin_change IS 'Pricing round 2 item 9: each change of a warehouse''s freight origin (the point its trucks leave from), before and after. Append-only; history starts with V20270306000100.';
