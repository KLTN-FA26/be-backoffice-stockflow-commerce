-- =============================================================================
-- Booking a vehicle without a carrier (owner decisions NC-1 ... NC-6, 04/12/2026)
-- =============================================================================
-- The warehouse books a vehicle outside the system. What it records is the plate, the driver, the agreed price and a
-- note; there is no carrier to choose, so the carrier catalogue goes, and the waybill number (still required before the
-- handover) is made by the system when the vehicle is booked:
--
--     <company>-<warehouse prefix>-<YYMMDD>-<3-digit sequence of that warehouse on that day>-<Luhn check digit>
--     e.g. SFC-HAN-261204-007-7 (decision NC-2c; the company code is a setting, SFC by default; the check digit is the
--     Luhn digit of the date and the sequence, 261204007 here)
--
-- It is no longer typed or imported, so nothing writes it by hand: the correction after the vehicle left goes with the
-- carrier, and the file import (kept, same tables and permission) books vehicles instead of recording numbers: its
-- columns are the load code, plate, driver, phone and agreed price. Loads that already carry a number keep it.
--
--  1. Guard: a waybill number held by two live loads stops the migration (the index below is system-wide now).
--  2. dispatch_load / load_booking_cancellation / shipment / order_shipment lose their carrier columns, CHECKs and FKs;
--     ck_shipment_handed_over_load is stated again without carrier_id.
--  3. fulfillment.carrier is dropped.
--  4. The waybill number: one counter row per (warehouse, day), locked by the booking's transaction; a unique index
--     on the number; 'SYSTEM' as a source of the waybill history; booked loads that never had a number get one.
--  5. waybill_import_row keeps the agreed price of a line as written, and two new refusals.
--  6. The permissions fulfillment-carriers:* and fulfillment-waybill-corrections:* go, and the roles that held them
--     move their version.
--  7. event_publication: carrierName is cut out of the publications still waiting (VehicleHandedOver,
--     ShipmentStatusChanged), keeping Jackson's exact form (the registry finds a publication by its text).
-- No function or view mentions the dropped objects (checked against the schema of develop).

-- 1. Guard ---------------------------------------------------------------------------------------------------------
DO $$
DECLARE
    duplicates text;
BEGIN
    SELECT string_agg(waybill_no || ' (' || codes || ')', ', ')
      INTO duplicates
      FROM (SELECT waybill_no, string_agg(code, ', ' ORDER BY code) AS codes
              FROM fulfillment.dispatch_load
             WHERE waybill_no IS NOT NULL AND status <> 'CANCELLED'
             GROUP BY waybill_no
            HAVING count(*) > 1) d;
    IF duplicates IS NOT NULL THEN
        RAISE EXCEPTION 'Waybill numbers held by more than one live load - fix them before this migration: %', duplicates;
    END IF;
END $$;

-- 2. The carrier leaves the loads, the cancelled bookings and the shipments -------------------------------------------
DROP INDEX fulfillment.uk_dispatch_load_waybill;
ALTER TABLE fulfillment.dispatch_load DROP CONSTRAINT ck_dispatch_load_carrier;
ALTER TABLE fulfillment.dispatch_load DROP CONSTRAINT ck_dispatch_load_waybill_carrier;
ALTER TABLE fulfillment.dispatch_load DROP CONSTRAINT fk_dispatch_load_carrier;
DROP INDEX fulfillment.ix_dispatch_load_carrier;
ALTER TABLE fulfillment.dispatch_load DROP COLUMN carrier_id;

DROP INDEX fulfillment.ix_load_booking_cancellation_carrier;
ALTER TABLE fulfillment.load_booking_cancellation DROP CONSTRAINT fk_load_booking_cancellation_carrier;
ALTER TABLE fulfillment.load_booking_cancellation DROP COLUMN carrier_id;

ALTER TABLE fulfillment.shipment DROP CONSTRAINT ck_shipment_handed_over_load;
ALTER TABLE fulfillment.shipment DROP CONSTRAINT fk_shipment_carrier;
DROP INDEX fulfillment.ix_shipment_carrier;
ALTER TABLE fulfillment.shipment DROP COLUMN carrier_id;
ALTER TABLE fulfillment.shipment DROP COLUMN carrier;
ALTER TABLE fulfillment.shipment ADD CONSTRAINT ck_shipment_handed_over_load CHECK (
    status NOT IN ('HANDED_OVER', 'DELIVERED', 'DELIVERY_FAILED', 'RETURNED')
    OR whole_order_handover
    OR (load_id IS NOT NULL AND handed_over_by IS NOT NULL));

ALTER TABLE ordering.order_shipment DROP COLUMN carrier_name;

-- 3. The catalogue --------------------------------------------------------------------------------------------------
DROP TABLE fulfillment.carrier;

-- A booking carries an optional note (decision NC-1); a cancelled booking keeps it in its history.
ALTER TABLE fulfillment.dispatch_load ADD COLUMN booking_note varchar(500);
ALTER TABLE fulfillment.dispatch_load ADD CONSTRAINT ck_dispatch_load_booking_note
    CHECK (status <> 'PLANNED' OR booking_note IS NULL);
ALTER TABLE fulfillment.load_booking_cancellation ADD COLUMN booking_note varchar(500);

-- 4. The waybill number ---------------------------------------------------------------------------------------------
-- One row per warehouse and day. The booking upserts it (INSERT ... ON CONFLICT DO UPDATE ... RETURNING), which takes
-- the row's lock until its transaction ends: two bookings of one warehouse on one day queue up, take 1, 2, 3 ... and a
-- booking that rolls back gives its number back.
CREATE TABLE fulfillment.waybill_counter (
    warehouse_id uuid    NOT NULL,
    day          date    NOT NULL,
    last_seq     integer NOT NULL,
    CONSTRAINT pk_waybill_counter PRIMARY KEY (warehouse_id, day),
    CONSTRAINT fk_waybill_counter_warehouse FOREIGN KEY (warehouse_id) REFERENCES warehouse.warehouse (id),
    CONSTRAINT ck_waybill_counter_seq CHECK (last_seq >= 1)
);

-- One number is one live load's, across the whole system (it was one per carrier).
CREATE UNIQUE INDEX uk_dispatch_load_waybill ON fulfillment.dispatch_load (waybill_no)
    WHERE waybill_no IS NOT NULL AND status <> 'CANCELLED';

-- The history says where a number came from: the system makes it now (source SYSTEM, by whoever booked; no one when
-- this migration made it).
ALTER TABLE fulfillment.waybill_change DROP CONSTRAINT ck_waybill_change_source;
ALTER TABLE fulfillment.waybill_change ADD CONSTRAINT ck_waybill_change_source
    CHECK (source IN ('MANUAL', 'FILE', 'WEBHOOK', 'API', 'SYSTEM'));
ALTER TABLE fulfillment.waybill_change DROP CONSTRAINT ck_waybill_change_who;
ALTER TABLE fulfillment.waybill_change ADD CONSTRAINT ck_waybill_change_who CHECK (
    (source = 'WEBHOOK' AND changed_by IS NULL)
    OR (source IN ('MANUAL', 'FILE') AND changed_by IS NOT NULL)
    OR source IN ('API', 'SYSTEM'));

-- A vehicle booked or loading with no number yet (the number was typed or imported before; required before the
-- handover, now always there) is given one, in the order it was booked, by the day it was booked in Vietnam.
DO $$
DECLARE
    ld          record;
    booked_day  date;
    seq         integer;
    body        text;
    digits      text;
    total       integer;
    d           integer;
    doubled     boolean;
    i           integer;
    number      text;
BEGIN
    FOR ld IN
        SELECT l.id, l.warehouse_id, l.booked_at, w.prefix
          FROM fulfillment.dispatch_load l
          JOIN warehouse.warehouse w ON w.id = l.warehouse_id
         WHERE l.waybill_no IS NULL AND l.status IN ('VEHICLE_BOOKED', 'LOADING')
         ORDER BY l.booked_at, l.id
    LOOP
        booked_day := (COALESCE(ld.booked_at, now()) AT TIME ZONE 'Asia/Ho_Chi_Minh')::date;
        INSERT INTO fulfillment.waybill_counter (warehouse_id, day, last_seq)
        VALUES (ld.warehouse_id, booked_day, 1)
        ON CONFLICT (warehouse_id, day) DO UPDATE SET last_seq = fulfillment.waybill_counter.last_seq + 1
        RETURNING last_seq INTO seq;
        body := 'SFC-' || ld.prefix || '-' || to_char(booked_day, 'YYMMDD') || '-' || lpad(seq::text, 3, '0');
        -- Luhn over the digits of the date and the sequence, the rightmost doubled first.
        digits := to_char(booked_day, 'YYMMDD') || lpad(seq::text, 3, '0');
        total := 0;
        doubled := true;
        FOR i IN REVERSE length(digits)..1 LOOP
            d := substr(digits, i, 1)::integer;
            IF doubled THEN
                d := d * 2;
                IF d > 9 THEN d := d - 9; END IF;
            END IF;
            total := total + d;
            doubled := NOT doubled;
        END LOOP;
        number := body || '-' || ((10 - total % 10) % 10)::text;
        UPDATE fulfillment.dispatch_load
           SET waybill_no = number, version = version + 1, last_modified_at = now(), last_modified_by = 'flyway'
         WHERE id = ld.id;
        INSERT INTO fulfillment.waybill_change (id, load_id, old_waybill_no, new_waybill_no, source, changed_by,
                                                changed_at, reason, version, created_at, created_by)
        VALUES (gen_random_uuid(), ld.id, NULL, number, 'SYSTEM', NULL, now(),
                'Made by the system when booking stopped naming a carrier', 0, now(), 'flyway');
    END LOOP;
END $$;

-- 5. The file import books vehicles ----------------------------------------------------------------------------------
-- A line is a booking: load code, plate, driver, phone, agreed price (as written, like the other cells). The waybill
-- column of the old template is gone; the row shows the number the system made (waybill_no). Refusals of the old kind
-- stay allowed: rows already written have them.
ALTER TABLE fulfillment.waybill_import_row ADD COLUMN agreed_price varchar(255);
ALTER TABLE fulfillment.waybill_import_row DROP CONSTRAINT ck_waybill_import_row_problem;
ALTER TABLE fulfillment.waybill_import_row ADD CONSTRAINT ck_waybill_import_row_problem CHECK (
    (outcome = 'ERROR') = (problem IS NOT NULL)
    AND (problem IS NULL OR problem IN (
        'MISSING_FIELDS', 'INVALID_WAYBILL', 'INVALID_VEHICLE_DETAILS', 'LOAD_NOT_FOUND', 'LOAD_OUT_OF_SCOPE',
        'LOAD_REPEATED', 'LOAD_NOT_BOOKED', 'LOAD_CANCELLED', 'LOAD_LEFT', 'WAYBILL_FROM_CARRIER_API',
        'DUPLICATE_IN_FILE', 'DUPLICATE_IN_CARRIER', 'OVERWRITE_NOT_CONFIRMED',
        'INVALID_PRICE', 'LOAD_LOADING', 'PLAN_NOT_CONFIRMED')));

-- 6. Permissions ----------------------------------------------------------------------------------------------------
-- Every role that held one moves its version, so cached grants are dropped at once (ADR-0008).
WITH lost AS (
    DELETE FROM identity.role_permission rp
    USING identity.permission p
    WHERE rp.permission_id = p.id
      AND (p.code LIKE 'fulfillment-carriers:%' OR p.code LIKE 'fulfillment-waybill-corrections:%')
    RETURNING rp.role_id
)
UPDATE identity.app_role r SET version = version + 1
WHERE r.id IN (SELECT DISTINCT role_id FROM lost);

DELETE FROM identity.permission
WHERE code LIKE 'fulfillment-carriers:%' OR code LIKE 'fulfillment-waybill-corrections:%';

-- 7. Publications still waiting ---------------------------------------------------------------------------------------
-- A publication is found by its text, so the field leaves it in the form Jackson writes it: after another component,
-- null or a string (with its escapes).
UPDATE event_publication
   SET serialized_event = regexp_replace(serialized_event, ',"carrierName":(null|"([^"\\]|\\.)*")', '', 'g')
 WHERE event_type IN ('com.stockflow.contracts.VehicleHandedOver', 'com.stockflow.contracts.ShipmentStatusChanged')
   AND completion_date IS NULL
   AND serialized_event LIKE '%"carrierName":%';
