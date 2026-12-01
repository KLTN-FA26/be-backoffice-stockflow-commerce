-- =============================================================================
-- Coordinates on an API carrier's pickup point (kltn-docs 09 BR-29, 18 BR-13, decided 2026-12-01). Module:
-- fulfillment.
--
-- The pickup point is the address that failed on 30/11/2026: Ahamove could not place its text on the map and refused
-- the booking (400 INVALID_LOCATION). The warehouse manager can now pick a Goong suggestion for it; the point is kept
-- here and sent with the address text when a load is booked. A point typed by hand keeps none, and booking sends the
-- text alone, as before.
--
-- What changes: fulfillment.carrier_pickup_point.latitude / longitude / geo_source, nullable, with
-- ck_carrier_pickup_point_geo (as ck_address_geo). Nothing is backfilled (open question G15).
-- =============================================================================

ALTER TABLE fulfillment.carrier_pickup_point
    ADD COLUMN latitude   numeric(9, 6),
    ADD COLUMN longitude  numeric(9, 6),
    ADD COLUMN geo_source varchar(16);

ALTER TABLE fulfillment.carrier_pickup_point
    ADD CONSTRAINT ck_carrier_pickup_point_geo CHECK (
        (latitude IS NULL AND longitude IS NULL AND geo_source IS NULL)
        OR (latitude IS NOT NULL AND longitude IS NOT NULL AND geo_source IS NOT DISTINCT FROM 'GOONG'
            AND latitude BETWEEN 6 AND 24 AND longitude BETWEEN 102 AND 118));
