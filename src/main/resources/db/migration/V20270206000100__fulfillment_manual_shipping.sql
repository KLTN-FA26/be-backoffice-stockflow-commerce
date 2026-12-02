-- Shipping is declared by hand (owner decision 2026-12-02, kltn-docs 09; open-questions E28): the system books no
-- vehicle through a carrier's API, hears no carrier webhook, imports no delivery outcome file, keeps no trip budget and
-- asks for no overrun approval. The warehouse books a vehicle outside the system and types the carrier, the agreed price
-- (excluding VAT), plate, driver and waybill number; the warehouse manager records the milestones and the outcomes.
--
-- What changes, in order:
--   1. Data first, while the integration's tables still hold it (no archive, CLAUDE.md "Removing a feature"):
--      a. a load booked through Ahamove and still holding that order (carrier_booking BOOKED) but no waybill number
--         gets the Ahamove order id as its waybill number - unique per carrier among live loads, history row source API;
--      b. a booked load with no recorded price gets the price excluding VAT of the Ahamove order it rides on, read
--         from the order's booking answer (total_price - vat_fee) when that answer can be read;
--      c. a booked load of a carrier that was booked through its API and still has no price after 1b (an API booking
--         that gave none - "UNAVAILABLE" - or a booking made before prices were recorded) gets the reference rental
--         price, excluding VAT, of its plan vehicle's type (fulfillment.vehicle_type.rental_price); a type without one
--         takes the rental price of the priced type nearest by payload; with no priced type at all, a price by payload
--         (up to 1 t: 1 200 000; up to 2.5 t: 1 800 000; up to 5 t: 2 600 000; above: 3 500 000 VND). Every booking
--         of such a carrier then carries an agreed price, as a booking typed by hand must (owner decision 2026-12-02, CAR-NOPRICE);
--      d. a price left without a value anywhere else (a manual booking made before prices were recorded keeps none)
--         loses its time with it;
--      e. the journey milestones only a webhook could write (RETURNING, RETURNED) are removed; PICKED_UP and
--         IN_TRANSIT stay as the history the customer saw;
--      f. the event publications of the removed listeners and the scheduler lock of the removed sweeper go.
--   2. fulfillment.dispatch_load keeps booked_price and booked_price_at (its old price CHECKs are dropped before 1b); the VAT, source, trip budget, threshold and
--      overrun review columns go. load_booking_cancellation likewise.
--   3. tracking_milestone loses source and carrier_event_id and gains recorded_by (who typed it; NULL on the rows the
--      webhook wrote), PICKED_UP and IN_TRANSIT only.
--   4. shipment_pod_file and shipment_event lose their carrier-event columns (rows kept: a POD the webhook sent stays,
--      uploaded by nobody; a step it wrote stays with source CARRIER_WEBHOOK, a historical value).
--   5. The integration's tables go: carrier_api_call, carrier_booking, carrier_service_code, carrier_pickup_point,
--      carrier_event (and its guard function), delivery_outcome_import(_row), freight_overrun_review.
--   6. fulfillment.carrier keeps code, name, contact, phone and status; its connection columns go, so AHAMOVE is an
--      ordinary carrier declared by hand like every other.
-- Every statement is safe on a database that never held the rows it reads (empty joins update nothing).

-- 1a. The Ahamove order id becomes the waybill number of a load that has none.
WITH live AS (
    SELECT DISTINCT ON (b.load_id) b.load_id, b.carrier_id, b.carrier_order_id, b.requested_by, b.booked_at
      FROM fulfillment.carrier_booking b
     WHERE b.status = 'BOOKED' AND b.carrier_order_id IS NOT NULL
     ORDER BY b.load_id, b.booked_at DESC NULLS LAST, b.id DESC
), candidate AS (
    SELECT l.id AS load_id, l.carrier_id, live.carrier_order_id, live.requested_by,
           row_number() OVER (PARTITION BY l.carrier_id, live.carrier_order_id ORDER BY l.booked_at, l.id) AS rn
      FROM fulfillment.dispatch_load l
      JOIN live ON live.load_id = l.id AND live.carrier_id = l.carrier_id
     WHERE l.waybill_no IS NULL
       AND l.status IN ('VEHICLE_BOOKED', 'LOADING', 'DISPATCHED')
       AND live.carrier_order_id ~ '^[!-~]{1,64}$'
       AND NOT EXISTS (SELECT 1 FROM fulfillment.dispatch_load o
                        WHERE o.carrier_id = l.carrier_id AND o.waybill_no = live.carrier_order_id
                          AND o.status <> 'CANCELLED' AND o.id <> l.id)
), filled AS (
    UPDATE fulfillment.dispatch_load l
       SET waybill_no = c.carrier_order_id, version = l.version + 1, last_modified_at = NOW(),
           last_modified_by = 'flyway'
      FROM candidate c
     WHERE l.id = c.load_id AND c.rn = 1
    RETURNING l.id, c.carrier_order_id, c.requested_by
)
INSERT INTO fulfillment.waybill_change (id, load_id, old_waybill_no, new_waybill_no, source, changed_by, changed_at,
                                        reason, version, created_at, created_by)
SELECT gen_random_uuid(), f.id, NULL, f.carrier_order_id, 'API', f.requested_by, NOW(),
       'Carrier integration removed (2026-12-02): the Ahamove order id is the waybill number', 0, NOW(), 'flyway'
  FROM filled f;

-- The old price CHECKs tie a price to its source and budget, which 1b - 1d no longer set: they go first.
ALTER TABLE fulfillment.dispatch_load
    DROP CONSTRAINT IF EXISTS ck_dispatch_load_booked_price,
    DROP CONSTRAINT IF EXISTS ck_dispatch_load_price_planned,
    DROP CONSTRAINT IF EXISTS fk_dispatch_load_overrun_review;

-- 1b. The price of the Ahamove order a booked load without a price rides on, excluding VAT, when its answer reads.
CREATE FUNCTION fulfillment.tmp_ahamove_price_excl_vat(body text) RETURNS numeric
    LANGUAGE plpgsql IMMUTABLE AS $$
DECLARE
    doc   jsonb;
    total numeric;
    vat   numeric;
BEGIN
    IF body IS NULL THEN
        RETURN NULL;
    END IF;
    BEGIN
        doc := body::jsonb;
    EXCEPTION WHEN others THEN
        RETURN NULL;
    END;
    IF jsonb_typeof(doc -> 'order') = 'object' THEN
        doc := doc -> 'order';
    END IF;
    IF jsonb_typeof(doc -> 'total_price') <> 'number' THEN
        RETURN NULL;
    END IF;
    total := (doc ->> 'total_price')::numeric;
    vat := CASE WHEN jsonb_typeof(doc -> 'vat_fee') = 'number' THEN (doc ->> 'vat_fee')::numeric ELSE 0 END;
    IF total - vat < 0 THEN
        RETURN NULL;
    END IF;
    RETURN round(total - vat, 0);
END
$$;

WITH answered AS (
    SELECT DISTINCT ON (b.load_id) b.load_id, fulfillment.tmp_ahamove_price_excl_vat(c.response_body) AS price
      FROM fulfillment.carrier_booking b
      JOIN fulfillment.carrier_api_call c ON c.booking_id = b.id AND c.operation = 'BOOK' AND c.outcome = 'OK'
     WHERE b.status = 'BOOKED'
     ORDER BY b.load_id, c.called_at DESC, c.id DESC
)
UPDATE fulfillment.dispatch_load l
   SET booked_price = a.price, booked_price_at = COALESCE(l.booked_price_at, l.booked_at, NOW()),
       version = l.version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
  FROM answered a
 WHERE a.load_id = l.id AND a.price IS NOT NULL AND l.booked_price IS NULL
   AND l.status IN ('VEHICLE_BOOKED', 'LOADING', 'DISPATCHED');

DROP FUNCTION fulfillment.tmp_ahamove_price_excl_vat(text);

-- 1c. A booking of an API carrier still without a price takes the reference rental price of its vehicle's type.
WITH api_load AS (
    SELECT l.id, l.booked_at, vt.rental_price, vt.max_payload_kg
      FROM fulfillment.dispatch_load l
      JOIN fulfillment.carrier c ON c.id = l.carrier_id AND c.connection_type = 'API_BOOKING'
      LEFT JOIN fulfillment.load_plan_vehicle v ON v.id = l.load_plan_vehicle_id
      LEFT JOIN fulfillment.vehicle_type vt ON vt.id = v.vehicle_type_id
     WHERE l.booked_price IS NULL AND l.status IN ('VEHICLE_BOOKED', 'LOADING', 'DISPATCHED')
), priced AS (
    SELECT a.id, a.booked_at, round(COALESCE(a.rental_price,
               (SELECT t.rental_price FROM fulfillment.vehicle_type t
                 WHERE t.rental_price IS NOT NULL AND t.rental_price > 0
                 ORDER BY abs(t.max_payload_kg - COALESCE(a.max_payload_kg, 1000)), t.rental_price, t.id LIMIT 1),
               CASE WHEN COALESCE(a.max_payload_kg, 1000) <= 1000 THEN 1200000
                    WHEN a.max_payload_kg <= 2500 THEN 1800000
                    WHEN a.max_payload_kg <= 5000 THEN 2600000
                    ELSE 3500000 END), 0) AS price
      FROM api_load a
)
UPDATE fulfillment.dispatch_load l
   SET booked_price = p.price, booked_price_at = COALESCE(l.booked_at, NOW()), version = l.version + 1,
       last_modified_at = NOW(), last_modified_by = 'flyway'
  FROM priced p
 WHERE p.id = l.id;

-- 1d. No price is no price: the record of when it was taken goes with it (the new CHECK pairs them).
UPDATE fulfillment.dispatch_load SET booked_price_at = NULL WHERE booked_price IS NULL AND booked_price_at IS NOT NULL;

-- 1e. Milestones only a carrier's webhook could report.
ALTER TABLE fulfillment.tracking_milestone DISABLE TRIGGER trg_tracking_milestone_append_only;
DELETE FROM fulfillment.tracking_milestone WHERE milestone NOT IN ('PICKED_UP', 'IN_TRANSIT');
ALTER TABLE fulfillment.tracking_milestone ENABLE TRIGGER trg_tracking_milestone_append_only;

-- 1f. Events of the removed listeners would be retried for ever; the removed sweeper's lock row is idle.
DELETE FROM public.event_publication
 WHERE event_type IN ('com.stockflow.contracts.CarrierBookingCancelled',
                      'com.stockflow.fulfillment.internal.service.CarrierPodReported',
                      'com.stockflow.fulfillment.internal.service.FreightOverrunReviewRequested',
                      'com.stockflow.fulfillment.internal.service.FreightOverrunReviewDecided')
    OR listener_id LIKE '%CarrierBookingNotificationListener%'
    OR listener_id LIKE '%CarrierPodFetcher%'
    OR listener_id LIKE '%FreightOverrunNotices%';
DELETE FROM platform.shedlock WHERE name = 'fulfillment.settleCarrierBookings';

-- 2. The load keeps what the booking cost; the trip budget, its check and the API's VAT go.
DROP INDEX IF EXISTS fulfillment.ix_dispatch_load_overrun_review;
ALTER TABLE fulfillment.dispatch_load
    DROP COLUMN booked_price_vat,
    DROP COLUMN booked_price_source,
    DROP COLUMN freight_budget,
    DROP COLUMN freight_budget_status,
    DROP COLUMN overrun_threshold_percent,
    DROP COLUMN overrun_review_id,
    ADD CONSTRAINT ck_dispatch_load_booked_price CHECK ((booked_price IS NULL) = (booked_price_at IS NULL)
        AND (booked_price IS NULL OR booked_price >= 0)),
    ADD CONSTRAINT ck_dispatch_load_price_planned CHECK (status <> 'PLANNED' OR booked_price IS NULL);
COMMENT ON COLUMN fulfillment.dispatch_load.booked_price IS 'VC-11: the price agreed with the carrier for the booking, excluding VAT, typed with it (decision 2026-12-02: required for every booking). NULL while not booked, or on a booking made before prices were recorded.';
COMMENT ON COLUMN fulfillment.dispatch_load.booked_price_at IS 'When booked_price was recorded; NULL with it.';

ALTER TABLE fulfillment.load_booking_cancellation
    DROP CONSTRAINT IF EXISTS ck_load_booking_cancellation_price,
    DROP COLUMN booked_price_source,
    DROP COLUMN freight_budget,
    ADD CONSTRAINT ck_load_booking_cancellation_price CHECK (booked_price IS NULL OR booked_price >= 0);
COMMENT ON COLUMN fulfillment.load_booking_cancellation.booked_price IS 'VC-11: the agreed price of the booking taken off, excluding VAT, as the load had it.';

-- 3. A milestone is typed by the warehouse manager (09 §4.5).
ALTER TABLE fulfillment.tracking_milestone
    DROP CONSTRAINT IF EXISTS ck_tracking_milestone_event,
    DROP CONSTRAINT IF EXISTS ck_tracking_milestone_source,
    DROP CONSTRAINT IF EXISTS fk_tracking_milestone_event,
    DROP CONSTRAINT IF EXISTS ck_tracking_milestone_kind;
DROP INDEX IF EXISTS fulfillment.ix_tracking_milestone_event;
ALTER TABLE fulfillment.tracking_milestone
    DROP COLUMN source,
    DROP COLUMN carrier_event_id,
    ADD COLUMN recorded_by UUID,
    ADD CONSTRAINT fk_tracking_milestone_recorded_by FOREIGN KEY (recorded_by) REFERENCES identity.app_user (id),
    ADD CONSTRAINT ck_tracking_milestone_kind CHECK (milestone IN ('PICKED_UP', 'IN_TRANSIT'));
CREATE INDEX ix_tracking_milestone_recorded_by ON fulfillment.tracking_milestone (recorded_by)
    WHERE recorded_by IS NOT NULL;
COMMENT ON TABLE fulfillment.tracking_milestone IS 'A milestone of a vehicle''s journey the carrier told the warehouse about outside the system - picked up, on its way - typed by the warehouse manager on a load that left (kltn-docs 09 §4.5, decision 2026-12-02). One of each per load (uk_tracking_milestone), append-only; it moves no shipment or order.';
COMMENT ON COLUMN fulfillment.tracking_milestone.carrier_reported_at IS 'When the carrier said it happened, as typed.';
COMMENT ON COLUMN fulfillment.tracking_milestone.recorded_by IS 'Who typed it; NULL only on the rows the carrier''s webhook wrote before 2026-12-02.';

-- 4. Proofs of delivery and shipment steps keep their rows, not the carrier event they came from.
ALTER TABLE fulfillment.shipment_pod_file
    DROP CONSTRAINT IF EXISTS ck_shipment_pod_file_source,
    DROP CONSTRAINT IF EXISTS uk_shipment_pod_file_carrier_event,
    DROP CONSTRAINT IF EXISTS fk_shipment_pod_file_carrier_event,
    DROP COLUMN carrier_event_id;
COMMENT ON COLUMN fulfillment.shipment_pod_file.uploaded_by IS 'Who uploaded it; NULL only on a proof of delivery the carrier''s webhook sent before 2026-12-02.';
DROP INDEX IF EXISTS fulfillment.uk_shipment_event_carrier;
ALTER TABLE fulfillment.shipment_event
    DROP CONSTRAINT IF EXISTS ck_shipment_event_payload,
    DROP COLUMN carrier_event_id,
    DROP COLUMN raw_payload;
COMMENT ON COLUMN fulfillment.shipment_event.source IS 'MANUAL (a person recorded it). CARRIER_WEBHOOK and CARRIER_POLL are history: the carrier integration that wrote them was removed on 2026-12-02.';

-- 5. The integration's tables, children first.
DROP TABLE fulfillment.carrier_api_call;
DROP TABLE fulfillment.carrier_booking;
DROP TABLE fulfillment.carrier_service_code;
DROP TABLE fulfillment.carrier_pickup_point;
DROP TABLE fulfillment.carrier_event;
DROP FUNCTION IF EXISTS fulfillment.carrier_event_guard();
DROP TABLE fulfillment.delivery_outcome_import_row;
DROP TABLE fulfillment.delivery_outcome_import;
DROP TABLE fulfillment.freight_overrun_review;

-- 6. A carrier is a catalogue entry, nothing to connect to.
ALTER TABLE fulfillment.carrier
    DROP CONSTRAINT IF EXISTS ck_carrier_api_account,
    DROP CONSTRAINT IF EXISTS ck_carrier_api_environment,
    DROP CONSTRAINT IF EXISTS ck_carrier_connection_api_booking,
    DROP CONSTRAINT IF EXISTS ck_carrier_connection_manual,
    DROP CONSTRAINT IF EXISTS ck_carrier_connection_type,
    DROP CONSTRAINT IF EXISTS ck_carrier_connection_webhook_load,
    DROP CONSTRAINT IF EXISTS ck_carrier_failure_reason_map,
    DROP CONSTRAINT IF EXISTS ck_carrier_secrets_sealed,
    DROP CONSTRAINT IF EXISTS ck_carrier_webhook_auth_header,
    DROP CONSTRAINT IF EXISTS ck_carrier_webhook_auth_next,
    DROP COLUMN connection_type,
    DROP COLUMN webhook_enabled,
    DROP COLUMN webhook_secret_sealed,
    DROP COLUMN webhook_auth_header,
    DROP COLUMN webhook_auth_value_sealed,
    DROP COLUMN webhook_auth_value_next_sealed,
    DROP COLUMN api_environment,
    DROP COLUMN api_account,
    DROP COLUMN api_key_sealed,
    DROP COLUMN failure_reason_map;
COMMENT ON TABLE fulfillment.carrier IS 'The carrier catalogue: code, name, contact, phone, status. Every carrier is booked outside the system and declared by hand (decision 2026-12-02).';
