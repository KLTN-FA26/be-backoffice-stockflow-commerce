-- =============================================================================
-- Coordinates on the customer's address book (kltn-docs 18 BR-13, decided 2026-12-01). Module: customer.
--
-- Why: Ahamove places a booking's points by geocoding the address text, and on 30/11/2026 it refused one
-- (400 INVALID_LOCATION) because it could not find the pickup on the map. A delivery address is locked once the first
-- carton is labelled (08 BR-04), which is before booking, so a wrong one found then cannot be fixed. Address inputs
-- now offer Goong suggestions; the address the user picks is kept with its coordinates, the order copies them
-- (14 BR-24, 17 BR-32) and booking sends them with the text (09 BR-29).
--
-- What changes:
--   * customer.address.latitude / longitude numeric(9,6) and geo_source varchar(16), all nullable. NULL = not placed
--     on the map: typed by hand, or saved before this migration. Nothing is backfilled (18 BR-13, open question G15):
--     guessing a point from text already saved is exactly the blind geocoding the rule forbids.
--   * ck_address_geo: the three are all set or all NULL; the source is GOONG (IS NOT DISTINCT FROM: a plain = with a
--     NULL source is NULL, and a CHECK that is NULL passes); the pair lies within Vietnam (islands
--     included, with a margin) - the same bounds as com.stockflow.common.domain.GeoPoint.
-- =============================================================================

ALTER TABLE customer.address
    ADD COLUMN latitude   numeric(9, 6),
    ADD COLUMN longitude  numeric(9, 6),
    ADD COLUMN geo_source varchar(16);

ALTER TABLE customer.address
    ADD CONSTRAINT ck_address_geo CHECK (
        (latitude IS NULL AND longitude IS NULL AND geo_source IS NULL)
        OR (latitude IS NOT NULL AND longitude IS NOT NULL AND geo_source IS NOT DISTINCT FROM 'GOONG'
            AND latitude BETWEEN 6 AND 24 AND longitude BETWEEN 102 AND 118));

COMMENT ON COLUMN customer.address.latitude IS 'Latitude of the Goong suggestion the user picked (18 BR-13); NULL = not placed on the map';
COMMENT ON COLUMN customer.address.longitude IS 'Longitude of the Goong suggestion the user picked (18 BR-13); NULL = not placed on the map';
COMMENT ON COLUMN customer.address.geo_source IS 'Where the coordinates came from: GOONG; NULL with no coordinates';
