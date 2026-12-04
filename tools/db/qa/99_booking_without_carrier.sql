-- =============================================================================
-- Adversarial checks of booking a vehicle without a carrier (owner decisions NC-1 ... NC-6, 04/12/2026;
-- V20270311000200): the carrier catalogue, every carrier column and the carrier permissions are gone; the waybill
-- number is one live load's across the whole system (uk_dispatch_load_waybill); its history can say the system made it
-- (source SYSTEM, nobody or the booker named); the warehouse's daily counter is one row per warehouse and day, never
-- below 1; a booking carries an optional note, none while the load is PLANNED (ck_dispatch_load_booking_note);
-- a shipment is handed over on a load, with no carrier on it (ck_shipment_handed_over_load); the bulk import's rows keep
-- the price as written and the new refusals. Needs the demo seed's editor and warehouse HCM. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
CREATE FUNCTION pg_temp.expect_fail_by(label TEXT, rule TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM NOT LIKE '%' || rule || '%' THEN
            RAISE EXCEPTION 'FAIL  %: refused, but not by %: %', label, rule, SQLERRM;
        END IF;
        RAISE NOTICE 'ok    %  [%]', label, rule;
        RETURN;
    END;
    RAISE EXCEPTION 'FAIL  %: the database accepted it', label;
END $$;

CREATE FUNCTION pg_temp.expect_ok(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    EXECUTE stmt;
    SET CONSTRAINTS ALL IMMEDIATE;
    SET CONSTRAINTS ALL DEFERRED;
    RAISE NOTICE 'ok    %', label;
EXCEPTION WHEN OTHERS THEN
    RAISE EXCEPTION 'FAIL  %: %', label, SQLERRM;
END $$;

CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

-- The system roles holding a code, by role code, sorted.
CREATE FUNCTION pg_temp.holders(code TEXT) RETURNS TEXT[] LANGUAGE sql AS $$
    SELECT coalesce(array_agg(r.code::text ORDER BY r.code), ARRAY[]::TEXT[])
      FROM identity.role_permission rp
      JOIN identity.app_role r ON r.id = rp.role_id
      JOIN identity.permission p ON p.id = rp.permission_id
     WHERE p.code = $1 AND r.is_system
$$;


-- Fixtures: two loads of two warehouses' plans need no plan to be cancelled, a PLANNED one needs a plan's vehicle.
INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, status, cancelled_at, cancel_reason,
                                       waybill_no)
VALUES (md5('qa99nc:c')::uuid, 'LD-QA-NC-C', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'CANCELLED', NOW(), 'qa',
        'SFC-HCM-261204-001-0');

\echo '--- the carrier is gone'
SELECT pg_temp.expect_true('N1 no carrier table, no carrier column on a load, a cancelled booking, a shipment or the order''s shipment', NOT EXISTS (
    SELECT 1 FROM information_schema.columns
     WHERE (table_schema, table_name, column_name) IN (
         ('fulfillment', 'dispatch_load', 'carrier_id'), ('fulfillment', 'load_booking_cancellation', 'carrier_id'),
         ('fulfillment', 'shipment', 'carrier_id'), ('fulfillment', 'shipment', 'carrier'),
         ('ordering', 'order_shipment', 'carrier_name'))
        OR (table_schema = 'fulfillment' AND table_name = 'carrier')));
SELECT pg_temp.expect_true('N2 no permission of the carrier catalogue or of correcting a waybill number is left', NOT EXISTS (
    SELECT 1 FROM identity.permission
     WHERE code LIKE 'fulfillment-carriers:%' OR code LIKE 'fulfillment-waybill-corrections:%'));
SELECT pg_temp.expect_true('N3 the bulk import (its permission) is the dispatcher''s and the manager''s still',
    pg_temp.holders('fulfillment-waybill-imports:CREATE') = ARRAY['SYSTEM_ADMIN', 'WAREHOUSE_MANAGER', 'WAREHOUSE_STAFF']);

\echo '--- the waybill number is unique across the system'
SELECT pg_temp.expect_ok('N4 a live load with a number', $q$
    INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, vehicle_plate, status, loading_started_at,
                                           dispatched_at, dispatched_by, shipment_count, package_count, waybill_no)
    VALUES (md5('qa99nc:a')::uuid, 'LD-QA-NC-A', gen_random_uuid(), md5('demo:wh:HCM')::uuid, '51C-1', 'DISPATCHED',
            NOW(), NOW(), md5('demo:user:editor')::uuid, 1, 1, 'SFC-HCM-261204-002-8') $q$);
SELECT pg_temp.expect_fail_by('N5 the same number on another live load', 'uk_dispatch_load_waybill', $q$
    INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, vehicle_plate, status, loading_started_at,
                                           dispatched_at, dispatched_by, shipment_count, package_count, waybill_no)
    VALUES (gen_random_uuid(), 'LD-QA-NC-B', gen_random_uuid(), md5('demo:wh:HCM')::uuid, '51C-2', 'DISPATCHED',
            NOW(), NOW(), md5('demo:user:editor')::uuid, 1, 1, 'SFC-HCM-261204-002-8') $q$);
SELECT pg_temp.expect_ok('N6 a cancelled load may hold the same number', $q$
    INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, status, cancelled_at, cancel_reason,
                                           waybill_no)
    VALUES (gen_random_uuid(), 'LD-QA-NC-D', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'CANCELLED', NOW(), 'qa',
            'SFC-HCM-261204-002-8') $q$);
SELECT pg_temp.expect_fail_by('N7 a dispatched load without its number', 'ck_dispatch_load_dispatched_waybill', $q$
    INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, vehicle_plate, status, loading_started_at,
                                           dispatched_at, dispatched_by, shipment_count, package_count)
    VALUES (gen_random_uuid(), 'LD-QA-NC-E', gen_random_uuid(), md5('demo:wh:HCM')::uuid, '51C-3', 'DISPATCHED',
            NOW(), NOW(), md5('demo:user:editor')::uuid, 1, 1) $q$);

\echo '--- the history: the system made the number'
SELECT pg_temp.expect_ok('N8 made by the system, for whoever booked', $q$
    INSERT INTO fulfillment.waybill_change (id, load_id, old_waybill_no, new_waybill_no, source, changed_by, changed_at)
    VALUES (gen_random_uuid(), md5('qa99nc:a')::uuid, NULL, 'SFC-HCM-261204-002-8', 'SYSTEM',
            md5('demo:user:editor')::uuid, NOW()) $q$);
SELECT pg_temp.expect_ok('N9 made by the system with nobody named (a number a migration made)', $q$
    INSERT INTO fulfillment.waybill_change (id, load_id, old_waybill_no, new_waybill_no, source, changed_by, changed_at)
    VALUES (gen_random_uuid(), md5('qa99nc:c')::uuid, NULL, 'SFC-HCM-261204-001-0', 'SYSTEM', NULL, NOW()) $q$);
SELECT pg_temp.expect_fail_by('N10 an unknown source', 'ck_waybill_change_source', $q$
    INSERT INTO fulfillment.waybill_change (id, load_id, old_waybill_no, new_waybill_no, source, changed_by, changed_at)
    VALUES (gen_random_uuid(), md5('qa99nc:a')::uuid, NULL, 'X', 'TYPED', NULL, NOW()) $q$);
SELECT pg_temp.expect_fail_by('N11 a typed number (MANUAL) with nobody named', 'ck_waybill_change_who', $q$
    INSERT INTO fulfillment.waybill_change (id, load_id, old_waybill_no, new_waybill_no, source, changed_by, changed_at)
    VALUES (gen_random_uuid(), md5('qa99nc:a')::uuid, NULL, 'Y', 'MANUAL', NULL, NOW()) $q$);

\echo '--- the daily counter of a warehouse'
SELECT pg_temp.expect_ok('N12 a counter row of a warehouse and day', $q$
    INSERT INTO fulfillment.waybill_counter (warehouse_id, day, last_seq)
    VALUES (md5('demo:wh:HCM')::uuid, DATE '2026-12-04', 1) $q$);
SELECT pg_temp.expect_fail_by('N13 two rows for one warehouse and day', 'pk_waybill_counter', $q$
    INSERT INTO fulfillment.waybill_counter (warehouse_id, day, last_seq)
    VALUES (md5('demo:wh:HCM')::uuid, DATE '2026-12-04', 5) $q$);
SELECT pg_temp.expect_fail_by('N14 a sequence below 1', 'ck_waybill_counter_seq', $q$
    INSERT INTO fulfillment.waybill_counter (warehouse_id, day, last_seq)
    VALUES (md5('demo:wh:HCM')::uuid, DATE '2026-12-05', 0) $q$);
SELECT pg_temp.expect_fail_by('N15 a warehouse that does not exist', 'fk_waybill_counter_warehouse', $q$
    INSERT INTO fulfillment.waybill_counter (warehouse_id, day, last_seq)
    VALUES (gen_random_uuid(), DATE '2026-12-05', 1) $q$);
SELECT pg_temp.expect_ok('N16 the booking''s upsert takes the next number of the day', $q$
    INSERT INTO fulfillment.waybill_counter (warehouse_id, day, last_seq)
    VALUES (md5('demo:wh:HCM')::uuid, DATE '2026-12-04', 1)
    ON CONFLICT (warehouse_id, day) DO UPDATE SET last_seq = fulfillment.waybill_counter.last_seq + 1 $q$);
SELECT pg_temp.expect_true('N17 it is 2: the row was 1 and no number repeats', (
    SELECT last_seq FROM fulfillment.waybill_counter
     WHERE warehouse_id = md5('demo:wh:HCM')::uuid AND day = DATE '2026-12-04') = 2);

\echo '--- the booking''s note'
SELECT pg_temp.expect_ok('N18 a booked load with its note', $q$
    UPDATE fulfillment.dispatch_load SET booking_note = 'cổng 3' WHERE id = md5('qa99nc:a')::uuid $q$);
SELECT pg_temp.expect_fail_by('N19 a note on a load still PLANNED', 'ck_dispatch_load_booking_note', $q$
    UPDATE fulfillment.dispatch_load SET status = 'PLANNED', booking_note = 'x' WHERE id = md5('qa99nc:c')::uuid $q$);

\echo '--- the import rows keep the price as written'
SELECT pg_temp.expect_ok('N20 an import line with its price and a refusal of the new kind', $q$
    WITH imp AS (
        INSERT INTO fulfillment.waybill_import (id, file_name, storage_key, uploaded_by, uploaded_at, rows_total, rows_applied,
                                                rows_rejected, warehouse_id)
        VALUES (md5('qa99nc:imp')::uuid, 'dat-xe.csv', 'waybill-imports/qa.csv', md5('demo:user:editor')::uuid, NOW(), 1, 0, 1,
                md5('demo:wh:HCM')::uuid) RETURNING id)
    INSERT INTO fulfillment.waybill_import_row (id, import_id, line_no, load_code, vehicle_plate, driver_name, driver_phone,
                                                agreed_price, outcome, problem)
    SELECT gen_random_uuid(), id, 2, 'LD-QA-NC-A', '51C-1', 'An', '0900', '1.500.000', 'ERROR', 'INVALID_PRICE' FROM imp $q$);

\echo '--- a shipment is handed over on a load, with no carrier on it'
SELECT pg_temp.expect_true('N21 the check names the load and who handed it over, not a carrier',
    (SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'ck_shipment_handed_over_load') NOT LIKE '%carrier%'
    AND (SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'ck_shipment_handed_over_load') LIKE '%load_id%');

ROLLBACK;
\echo 'PASS 99_booking_without_carrier'
