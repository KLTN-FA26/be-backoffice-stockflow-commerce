-- =============================================================================
-- A producer's address (quote rework 2026-12-18; THIET-KE-BE §2 L0). Module: order.
--
-- A pricing request's route gives each line a producer, and the Accountant prices the line freight included from the
-- producer's works to the warehouse and on to the customer: a route therefore names only a producer with an address
-- (tg_pricing_request_route_line_producer, PricingRequest.lockRoute). Nullable for the producers registered before -
-- the catalogue cannot invent where they are; the demo producers get theirs with the demo seed - and required by the
-- producer's write requests from now on. Never blank.
-- =============================================================================

ALTER TABLE ordering.producer
    ADD COLUMN address VARCHAR(500),
    ADD CONSTRAINT ck_producer_address CHECK (address IS NULL OR btrim(address) <> '');

COMMENT ON COLUMN ordering.producer.address IS 'Where the producer prints: what the Accountant prices a route''s freight from. A route names only a producer with one; NULL for producers registered before it was asked.';
