-- =============================================================================
-- The carrier call log records price estimates (kltn-docs 09 BR-30, decided 2026-12-01). Module: fulfillment.
--
-- Before an API carrier's order is created, the booking dialog asks the carrier's estimate (Ahamove
-- POST /v3/orders/estimates) for every vehicle type mapped in the pickup's province. Like every carrier call it is
-- written to fulfillment.carrier_api_call - the only record of it: the price is a reference, never stored as a booking
-- or customer price, and there is no table of its own.
--
-- What changes: ck_carrier_api_call_operation also allows 'ESTIMATE'. Nothing else; no rows change.
-- Version: above the Goong branch's V20270201000100-400 so the two branches never collide.
-- =============================================================================

ALTER TABLE fulfillment.carrier_api_call DROP CONSTRAINT ck_carrier_api_call_operation;

ALTER TABLE fulfillment.carrier_api_call
    ADD CONSTRAINT ck_carrier_api_call_operation
        CHECK (operation IN ('TOKEN', 'SERVICES', 'BOOK', 'CANCEL', 'STATUS', 'ESTIMATE'));
