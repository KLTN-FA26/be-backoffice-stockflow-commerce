-- =============================================================================
-- A producer's address (quote rework 2026-12-18; THIET-KE-BE §2 L0). Module: order.
--
-- The Accountant prices a pricing request's line freight included, reading where every producer able to print it
-- works (the costing facts list them, with their addresses; owner 20/12, no producer is chosen for a request).
-- Nullable for the producers registered before - the catalogue cannot invent where they are; the demo producers get
-- theirs with the demo seed - and required by the producer's write requests from now on. Never blank.
-- =============================================================================

ALTER TABLE ordering.producer
    ADD COLUMN address VARCHAR(500),
    ADD CONSTRAINT ck_producer_address CHECK (address IS NULL OR btrim(address) <> '');

COMMENT ON COLUMN ordering.producer.address IS 'Where the producer prints, shown in a pricing request''s costing facts so the Accountant can estimate freight; NULL for producers registered before it was asked.';
