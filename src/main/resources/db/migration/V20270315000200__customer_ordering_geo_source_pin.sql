-- =============================================================================
-- A point may come from a dragged map pin (owner decision 2026-12-04). Modules: customer, order.
--
-- Why: a Goong suggestion is not always where the gate is (an industrial park answers its centre). The address forms
-- now let the user drag the pin to the exact place; that point is kept with geo_source PIN, beside GOONG (a
-- suggestion picked). Still never geocoded from typed text (kltn-docs 18 BR-13): a PIN is a place the user chose on
-- the map. com.stockflow.common.domain.GeoPoint.Source gains PIN in the same change.
--
-- What changes: every CHECK that held a point's source to GOONG admits PIN too, the rest of each rule unchanged (all
-- three set or all NULL, inside Vietnam; the source tested IS NOT NULL first, since a NULL IN (...) is NULL and a CHECK
-- that is NULL passes). A customer's address point travels into the quote's and the order's
-- snapshot and the order's address change log, so all of them take it:
--   customer.address              ck_address_geo
--   ordering.customer_order       ck_customer_order_shipping_geo, ck_customer_order_billing_geo
--   ordering.order_address_change ck_order_address_change_previous_geo, ck_order_address_change_new_geo
--   ordering.quote                ck_quote_delivery_geo
-- (ordering.freight_origin: V20270315000100. freight_road_distance.source stays GOONG: it says who measured the road.)
-- =============================================================================

ALTER TABLE customer.address
    DROP CONSTRAINT ck_address_geo,
    ADD CONSTRAINT ck_address_geo CHECK (
        (latitude IS NULL AND longitude IS NULL AND geo_source IS NULL)
        OR (latitude IS NOT NULL AND longitude IS NOT NULL AND geo_source IS NOT NULL AND geo_source IN ('GOONG', 'PIN')
            AND latitude BETWEEN 6 AND 24 AND longitude BETWEEN 102 AND 118));

ALTER TABLE ordering.customer_order
    DROP CONSTRAINT ck_customer_order_shipping_geo,
    ADD CONSTRAINT ck_customer_order_shipping_geo CHECK (
        (shipping_latitude IS NULL AND shipping_longitude IS NULL AND shipping_geo_source IS NULL)
        OR (shipping_latitude IS NOT NULL AND shipping_longitude IS NOT NULL AND shipping_geo_source IS NOT NULL AND shipping_geo_source IN ('GOONG', 'PIN')
            AND shipping_latitude BETWEEN 6 AND 24 AND shipping_longitude BETWEEN 102 AND 118)),
    DROP CONSTRAINT ck_customer_order_billing_geo,
    ADD CONSTRAINT ck_customer_order_billing_geo CHECK (
        (billing_latitude IS NULL AND billing_longitude IS NULL AND billing_geo_source IS NULL)
        OR (billing_latitude IS NOT NULL AND billing_longitude IS NOT NULL AND billing_geo_source IS NOT NULL AND billing_geo_source IN ('GOONG', 'PIN')
            AND billing_latitude BETWEEN 6 AND 24 AND billing_longitude BETWEEN 102 AND 118));

ALTER TABLE ordering.order_address_change
    DROP CONSTRAINT ck_order_address_change_previous_geo,
    ADD CONSTRAINT ck_order_address_change_previous_geo CHECK (
        (previous_latitude IS NULL AND previous_longitude IS NULL AND previous_geo_source IS NULL)
        OR (previous_latitude IS NOT NULL AND previous_longitude IS NOT NULL AND previous_geo_source IS NOT NULL AND previous_geo_source IN ('GOONG', 'PIN')
            AND previous_latitude BETWEEN 6 AND 24 AND previous_longitude BETWEEN 102 AND 118)),
    DROP CONSTRAINT ck_order_address_change_new_geo,
    ADD CONSTRAINT ck_order_address_change_new_geo CHECK (
        (new_latitude IS NULL AND new_longitude IS NULL AND new_geo_source IS NULL)
        OR (new_latitude IS NOT NULL AND new_longitude IS NOT NULL AND new_geo_source IS NOT NULL AND new_geo_source IN ('GOONG', 'PIN')
            AND new_latitude BETWEEN 6 AND 24 AND new_longitude BETWEEN 102 AND 118));

ALTER TABLE ordering.quote
    DROP CONSTRAINT ck_quote_delivery_geo,
    ADD CONSTRAINT ck_quote_delivery_geo CHECK (
        (delivery_latitude IS NULL AND delivery_longitude IS NULL AND delivery_geo_source IS NULL)
        OR (delivery_latitude IS NOT NULL AND delivery_longitude IS NOT NULL AND delivery_line1 IS NOT NULL
            AND delivery_geo_source IS NOT NULL AND delivery_geo_source IN ('GOONG', 'PIN')
            AND delivery_latitude BETWEEN 6 AND 24 AND delivery_longitude BETWEEN 102 AND 118));

COMMENT ON COLUMN customer.address.geo_source IS 'Where the coordinates came from: GOONG (a Goong suggestion picked) or PIN (the map pin dragged by hand); NULL with no coordinates';
