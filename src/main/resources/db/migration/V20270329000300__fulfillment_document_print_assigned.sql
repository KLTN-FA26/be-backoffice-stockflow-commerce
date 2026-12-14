-- =============================================================================
-- The handover document pack of an assigned trip (kltn-docs 09 §4.2 step 8, BR-23, BR-37; XR-2, delivery round P2 q1).
--
-- The pack is printed once the trip has its vehicle and driver (ASSIGNED) - a LOADING trip of before still prints it,
-- and a trip that left prints a copy. The print records the trip's status as it was; VEHICLE_BOOKED stays allowed for
-- the prints of before (no trip is booked any more).
-- =============================================================================

ALTER TABLE fulfillment.dispatch_load_document_print DROP CONSTRAINT ck_dispatch_load_document_print_status;
ALTER TABLE fulfillment.dispatch_load_document_print ADD CONSTRAINT ck_dispatch_load_document_print_status
    CHECK (load_status IN ('ASSIGNED', 'VEHICLE_BOOKED', 'LOADING', 'DISPATCHED'));
