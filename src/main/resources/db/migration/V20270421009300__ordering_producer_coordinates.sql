-- =============================================================================
-- A producer's address is picked with Goong, and its point kept with it (owner decision 2026-12-19). Module: order.
--
-- Why: the back-office now picks a producer's address (V20270421000200) from a Goong suggestion, which comes with its
-- coordinates; throwing them away would mean geocoding the text again the day the freight from the producer's works is
-- worked out from a road distance. Nothing reads them yet - no distance is calculated from them here.
--
-- What changes:
--   * latitude, longitude on ordering.producer: numeric(9,6), the type every point kept has (warehouse.warehouse,
--     customer.address, ordering.customer_order). Nullable: a producer registered before has none; the API requires
--     both with every address it is given.
--   * ck_producer_coordinates_range: decimal degrees, latitude -90..90, longitude -180..180 (the API's bounds).
--   * ck_producer_coordinates_pair: both or neither.
--   * ck_producer_coordinates_address: a point only with an address - a point of nothing named is not one.
--   Stated twice: Producer.changeAddress.
-- =============================================================================

ALTER TABLE ordering.producer
    ADD COLUMN latitude  NUMERIC(9,6),
    ADD COLUMN longitude NUMERIC(9,6),
    ADD CONSTRAINT ck_producer_coordinates_range CHECK (
        (latitude IS NULL OR latitude BETWEEN -90 AND 90)
        AND (longitude IS NULL OR longitude BETWEEN -180 AND 180)),
    ADD CONSTRAINT ck_producer_coordinates_pair CHECK ((latitude IS NULL) = (longitude IS NULL)),
    ADD CONSTRAINT ck_producer_coordinates_address CHECK (latitude IS NULL OR address IS NOT NULL);

COMMENT ON COLUMN ordering.producer.latitude IS 'Latitude of the producer''s address as picked with Goong, decimal degrees; with longitude or neither, only with an address. NULL for producers registered before it was asked.';
COMMENT ON COLUMN ordering.producer.longitude IS 'Longitude of the producer''s address as picked with Goong, decimal degrees; with latitude or neither, only with an address.';
