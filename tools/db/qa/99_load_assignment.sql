-- =============================================================================
-- Adversarial checks + happy paths: a trip given the company's own vehicle and driver (kltn-docs 09 BR-42, BR-49,
-- BR-23, BR-37, XR-2; V20270329000100 - V20270329000300).
--
-- Each rule is attacked by the statement that breaks only it (expect_fail_by names the rule): the assignment comes
-- whole and copies the plate and the driver's name; a vehicle of the trip's warehouse, AVAILABLE, of its plan vehicle's
-- type, and a driver profile of that warehouse, ACTIVE (tg_dispatch_load_assignment); one vehicle and one driver per
-- trip ASSIGNED or DISPATCHED (uk_dispatch_load_*_on_trip); nothing moves into VEHICLE_BOOKED or LOADING and the
-- booking columns are never written again; a vehicle or a driver on a trip is not stopped or moved
-- (tg_vehicle_on_trip, tg_driver_profile_on_trip); DISPATCHED needs the vehicle and driver or a plate; the history is
-- append-only; a pack printed of an ASSIGNED trip.
-- Needs the demo seed's editor, warehouse HCM, vehicle type TRUCK-2T5 and drivers demo.taixe.hcm.1 / .2 (with their
-- profiles at HCM), and one other warehouse with a driver profile. Rolled back at the end.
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

CREATE FUNCTION pg_temp.expect_true(label TEXT, ok BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF ok IS DISTINCT FROM TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

-- The parameter is not called username: in a SQL function the column of that name would win, and the lookup would
-- match every account.
CREATE FUNCTION pg_temp.driver(wanted TEXT) RETURNS uuid LANGUAGE sql STABLE AS
$$ SELECT u.id FROM identity.app_user u WHERE u.username = wanted $$;

-- A confirmed plan of HCM with two TRUCK-2T5 vehicles, a PLANNED trip on each.
INSERT INTO fulfillment.load_plan (id, code, request_id, warehouse_id, status, calculated_at, confirmed_at, confirmed_by,
                                   consolidation_allowed)
VALUES (md5('qa99la:plan')::uuid, 'LP-QA-LA', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'CONFIRMED', NOW(), NOW(),
        md5('demo:user:editor')::uuid, TRUE);
INSERT INTO fulfillment.load_plan_vehicle (id, load_plan_id, seq, vehicle_type_id, vehicle_code, vehicle_kind,
                                           inner_length_mm, inner_width_mm, inner_height_mm, max_payload_kg)
SELECT md5('qa99la:pv:' || n)::uuid, md5('qa99la:plan')::uuid, n, t.id, t.code, t.kind, t.inner_length_mm,
       t.inner_width_mm, t.inner_height_mm, t.max_payload_kg
  FROM fulfillment.vehicle_type t CROSS JOIN generate_series(1, 2) AS n WHERE t.code = 'TRUCK-2T5';
INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, status, load_plan_vehicle_id)
SELECT md5('qa99la:load:' || n)::uuid, 'SFC-QA-LA-' || n, gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'PLANNED',
       md5('qa99la:pv:' || n)::uuid
  FROM generate_series(1, 2) AS n;

-- Vehicles: two TRUCK-2T5 of HCM, one of another type at HCM, one of HCM's type at another warehouse.
INSERT INTO fulfillment.vehicle (id, plate, plate_key, vehicle_type_id, warehouse_id, status)
SELECT md5('qa99la:v:' || n)::uuid, 'QL' || n || '-100.0' || n, 'QL' || n || '1000' || n, t.id,
       md5('demo:wh:HCM')::uuid, 'AVAILABLE'
  FROM fulfillment.vehicle_type t CROSS JOIN generate_series(1, 2) AS n WHERE t.code = 'TRUCK-2T5';
INSERT INTO fulfillment.vehicle (id, plate, plate_key, vehicle_type_id, warehouse_id, status)
SELECT md5('qa99la:v:other-type')::uuid, 'QL3-100.03', 'QL310003', t.id, md5('demo:wh:HCM')::uuid, 'AVAILABLE'
  FROM fulfillment.vehicle_type t WHERE t.code <> 'TRUCK-2T5' AND t.kind <> 'CONTAINER' ORDER BY t.code LIMIT 1;
INSERT INTO fulfillment.vehicle (id, plate, plate_key, vehicle_type_id, warehouse_id, status)
SELECT md5('qa99la:v:elsewhere')::uuid, 'QL4-100.04', 'QL410004', t.id,
       (SELECT w.id FROM warehouse.warehouse w WHERE w.id <> md5('demo:wh:HCM')::uuid ORDER BY w.prefix LIMIT 1),
       'AVAILABLE'
  FROM fulfillment.vehicle_type t WHERE t.code = 'TRUCK-2T5';

\echo '--- the assignment on the trip'
SELECT pg_temp.expect_fail_by('A1 ASSIGNED without the plate copied (q2)', 'ck_dispatch_load_assigned', $q$
    UPDATE fulfillment.dispatch_load SET status = 'ASSIGNED', vehicle_id = md5('qa99la:v:1')::uuid,
           driver_user_id = pg_temp.driver('demo.taixe.hcm.1'), assigned_at = NOW(),
           assigned_by = md5('demo:user:editor')::uuid, driver_name = 'Tai'
     WHERE id = md5('qa99la:load:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('A2 when and by whom without a vehicle and a driver', 'ck_dispatch_load_assignment_whole', $q$
    UPDATE fulfillment.dispatch_load SET assigned_at = NOW(), assigned_by = md5('demo:user:editor')::uuid
     WHERE id = md5('qa99la:load:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('A3 a note with no assignment', 'ck_dispatch_load_assignment_whole', $q$
    UPDATE fulfillment.dispatch_load SET assignment_note = 'x' WHERE id = md5('qa99la:load:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('A4 a vehicle of another warehouse', 'tg_dispatch_load_assignment', $q$
    UPDATE fulfillment.dispatch_load SET status = 'ASSIGNED', vehicle_id = md5('qa99la:v:elsewhere')::uuid,
           driver_user_id = pg_temp.driver('demo.taixe.hcm.1'), assigned_at = NOW(),
           assigned_by = md5('demo:user:editor')::uuid, vehicle_plate = 'QL4-100.04', driver_name = 'Tai'
     WHERE id = md5('qa99la:load:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('A5 a vehicle of another type than the plan''s', 'tg_dispatch_load_assignment', $q$
    UPDATE fulfillment.dispatch_load SET status = 'ASSIGNED', vehicle_id = md5('qa99la:v:other-type')::uuid,
           driver_user_id = pg_temp.driver('demo.taixe.hcm.1'), assigned_at = NOW(),
           assigned_by = md5('demo:user:editor')::uuid, vehicle_plate = 'QL3-100.03', driver_name = 'Tai'
     WHERE id = md5('qa99la:load:1')::uuid $q$);
UPDATE fulfillment.vehicle SET status = 'MAINTENANCE' WHERE id = md5('qa99la:v:2')::uuid;
SELECT pg_temp.expect_fail_by('A6 a vehicle in maintenance', 'tg_dispatch_load_assignment', $q$
    UPDATE fulfillment.dispatch_load SET status = 'ASSIGNED', vehicle_id = md5('qa99la:v:2')::uuid,
           driver_user_id = pg_temp.driver('demo.taixe.hcm.1'), assigned_at = NOW(),
           assigned_by = md5('demo:user:editor')::uuid, vehicle_plate = 'QL2-100.02', driver_name = 'Tai'
     WHERE id = md5('qa99la:load:1')::uuid $q$);
UPDATE fulfillment.vehicle SET status = 'AVAILABLE' WHERE id = md5('qa99la:v:2')::uuid;
UPDATE fulfillment.driver_profile SET status = 'INACTIVE' WHERE user_id = pg_temp.driver('demo.taixe.hcm.2');
SELECT pg_temp.expect_fail_by('A7 a driver stopped (INACTIVE)', 'tg_dispatch_load_assignment', $q$
    UPDATE fulfillment.dispatch_load SET status = 'ASSIGNED', vehicle_id = md5('qa99la:v:1')::uuid,
           driver_user_id = pg_temp.driver('demo.taixe.hcm.2'), assigned_at = NOW(),
           assigned_by = md5('demo:user:editor')::uuid, vehicle_plate = 'QL1-100.01', driver_name = 'Lai'
     WHERE id = md5('qa99la:load:1')::uuid $q$);
UPDATE fulfillment.driver_profile SET status = 'ACTIVE' WHERE user_id = pg_temp.driver('demo.taixe.hcm.2');
SELECT pg_temp.expect_fail_by('A8 a driver whose profile is at another warehouse', 'tg_dispatch_load_assignment', $q$
    UPDATE fulfillment.dispatch_load SET status = 'ASSIGNED', vehicle_id = md5('qa99la:v:1')::uuid,
           driver_user_id = (SELECT p.user_id FROM fulfillment.driver_profile p
                              WHERE p.warehouse_id <> md5('demo:wh:HCM')::uuid ORDER BY p.user_id LIMIT 1),
           assigned_at = NOW(), assigned_by = md5('demo:user:editor')::uuid, vehicle_plate = 'QL1-100.01',
           driver_name = 'X'
     WHERE id = md5('qa99la:load:1')::uuid $q$);
SELECT pg_temp.expect_ok('A9 a vehicle and a driver of the warehouse, of the plan''s type', $q$
    UPDATE fulfillment.dispatch_load SET status = 'ASSIGNED', vehicle_id = md5('qa99la:v:1')::uuid,
           driver_user_id = pg_temp.driver('demo.taixe.hcm.1'), assigned_at = NOW(),
           assigned_by = md5('demo:user:editor')::uuid, vehicle_plate = 'QL1-100.01', driver_name = 'Tai',
           driver_phone = '0912000011', assignment_note = 'cổng 2'
     WHERE id = md5('qa99la:load:1')::uuid $q$);

\echo '--- BR-49: one trip not back yet per vehicle, per driver'
SELECT pg_temp.expect_fail_by('B1 the same vehicle on a second ASSIGNED trip', 'uk_dispatch_load_vehicle_on_trip', $q$
    UPDATE fulfillment.dispatch_load SET status = 'ASSIGNED', vehicle_id = md5('qa99la:v:1')::uuid,
           driver_user_id = pg_temp.driver('demo.taixe.hcm.2'), assigned_at = NOW(),
           assigned_by = md5('demo:user:editor')::uuid, vehicle_plate = 'QL1-100.01', driver_name = 'Lai'
     WHERE id = md5('qa99la:load:2')::uuid $q$);
SELECT pg_temp.expect_fail_by('B2 the same driver on a second ASSIGNED trip', 'uk_dispatch_load_driver_on_trip', $q$
    UPDATE fulfillment.dispatch_load SET status = 'ASSIGNED', vehicle_id = md5('qa99la:v:2')::uuid,
           driver_user_id = pg_temp.driver('demo.taixe.hcm.1'), assigned_at = NOW(),
           assigned_by = md5('demo:user:editor')::uuid, vehicle_plate = 'QL2-100.02', driver_name = 'Tai'
     WHERE id = md5('qa99la:load:2')::uuid $q$);

\echo '--- a vehicle or a driver on a trip stays as the trip needs it'
SELECT pg_temp.expect_fail_by('T1 a vehicle on a trip sent to maintenance', 'tg_vehicle_on_trip', $q$
    UPDATE fulfillment.vehicle SET status = 'MAINTENANCE' WHERE id = md5('qa99la:v:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('T2 a vehicle on a trip moved to another warehouse', 'tg_vehicle_on_trip', $q$
    UPDATE fulfillment.vehicle SET warehouse_id = (SELECT warehouse_id FROM fulfillment.vehicle
                                                     WHERE id = md5('qa99la:v:elsewhere')::uuid)
     WHERE id = md5('qa99la:v:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('T3 a driver on a trip stopped', 'tg_driver_profile_on_trip', $q$
    UPDATE fulfillment.driver_profile SET status = 'INACTIVE' WHERE user_id = pg_temp.driver('demo.taixe.hcm.1') $q$);
SELECT pg_temp.expect_ok('T4 the note of a vehicle on a trip may change', $q$
    UPDATE fulfillment.vehicle SET note = 'QA' WHERE id = md5('qa99la:v:1')::uuid $q$);

\echo '--- the booking is history'
SELECT pg_temp.expect_fail_by('H1 a trip moved into VEHICLE_BOOKED', 'tg_dispatch_load_assignment', $q$
    UPDATE fulfillment.dispatch_load SET status = 'VEHICLE_BOOKED', booked_at = NOW(), vehicle_id = NULL,
           driver_user_id = NULL, assigned_at = NULL, assigned_by = NULL, assignment_note = NULL
     WHERE id = md5('qa99la:load:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('H2 a trip moved into LOADING', 'tg_dispatch_load_assignment', $q$
    UPDATE fulfillment.dispatch_load SET status = 'LOADING', loading_started_at = NOW(), booked_at = NOW()
     WHERE id = md5('qa99la:load:2')::uuid $q$);
SELECT pg_temp.expect_fail_by('H3 a waybill number written', 'tg_dispatch_load_assignment', $q$
    UPDATE fulfillment.dispatch_load SET waybill_no = 'WB-QA' WHERE id = md5('qa99la:load:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('H4 a booked price written', 'tg_dispatch_load_assignment', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = 1, booked_price_at = NOW()
     WHERE id = md5('qa99la:load:2')::uuid $q$);
SELECT pg_temp.expect_fail_by('H5 a trip born with a booking', 'tg_dispatch_load_assignment', $q$
    INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, status, booking_note)
    VALUES (gen_random_uuid(), 'SFC-QA-LA-9', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'CANCELLED', 'x') $q$);
SELECT pg_temp.expect_fail_by('H6 an unknown status', 'ck_dispatch_load_status', $q$
    UPDATE fulfillment.dispatch_load SET status = 'BOOKED' WHERE id = md5('qa99la:load:2')::uuid $q$);

\echo '--- the handover of an assigned trip'
-- Without a vehicle, a plate or a waybill number every rule of a trip that left refuses it.
SELECT pg_temp.expect_fail_by('D1 DISPATCHED with neither the assignment nor a plate', 'ck_dispatch_load_', $q$
    UPDATE fulfillment.dispatch_load SET status = 'DISPATCHED', dispatched_at = NOW(),
           dispatched_by = md5('demo:user:editor')::uuid, loading_started_at = NOW(), shipment_count = 1,
           package_count = 1
     WHERE id = md5('qa99la:load:2')::uuid $q$);
SELECT pg_temp.expect_ok('D2 a pack printed of an ASSIGNED trip', $q$
    INSERT INTO fulfillment.dispatch_load_document_print (id, load_id, printed_at, printed_by, load_status, content_hash)
    VALUES (gen_random_uuid(), md5('qa99la:load:1')::uuid, NOW(), md5('demo:user:editor')::uuid, 'ASSIGNED',
            repeat('a', 64)) $q$);
SELECT pg_temp.expect_fail_by('D3 a pack printed of a PLANNED trip', 'ck_dispatch_load_document_print_status', $q$
    INSERT INTO fulfillment.dispatch_load_document_print (id, load_id, printed_at, printed_by, load_status, content_hash)
    VALUES (gen_random_uuid(), md5('qa99la:load:2')::uuid, NOW(), md5('demo:user:editor')::uuid, 'PLANNED',
            repeat('a', 64)) $q$);
SELECT pg_temp.expect_ok('D4 an assigned trip leaves with its vehicle and driver, no waybill number', $q$
    UPDATE fulfillment.dispatch_load SET status = 'DISPATCHED', dispatched_at = NOW(),
           dispatched_by = md5('demo:user:editor')::uuid, loading_started_at = NOW(), shipment_count = 1,
           package_count = 1
     WHERE id = md5('qa99la:load:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('D5 its vehicle on another trip while it is DISPATCHED (q3)', 'uk_dispatch_load_vehicle_on_trip', $q$
    UPDATE fulfillment.dispatch_load SET status = 'ASSIGNED', vehicle_id = md5('qa99la:v:1')::uuid,
           driver_user_id = pg_temp.driver('demo.taixe.hcm.2'), assigned_at = NOW(),
           assigned_by = md5('demo:user:editor')::uuid, vehicle_plate = 'QL1-100.01', driver_name = 'Lai'
     WHERE id = md5('qa99la:load:2')::uuid $q$);

\echo '--- unassigned: PLANNED names no vehicle'
SELECT pg_temp.expect_ok('U1 the second trip assigned, then unassigned', $q$
    UPDATE fulfillment.dispatch_load SET status = 'ASSIGNED', vehicle_id = md5('qa99la:v:2')::uuid,
           driver_user_id = pg_temp.driver('demo.taixe.hcm.2'), assigned_at = NOW(),
           assigned_by = md5('demo:user:editor')::uuid, vehicle_plate = 'QL2-100.02', driver_name = 'Lai'
     WHERE id = md5('qa99la:load:2')::uuid $q$);
SELECT pg_temp.expect_fail_by('U2 back to PLANNED keeping the vehicle', 'ck_dispatch_load_assigned', $q$
    UPDATE fulfillment.dispatch_load SET status = 'PLANNED' WHERE id = md5('qa99la:load:2')::uuid $q$);
SELECT pg_temp.expect_ok('U3 back to PLANNED, the assignment cleared', $q$
    UPDATE fulfillment.dispatch_load SET status = 'PLANNED', vehicle_id = NULL, driver_user_id = NULL,
           assigned_at = NULL, assigned_by = NULL, vehicle_plate = NULL, driver_name = NULL
     WHERE id = md5('qa99la:load:2')::uuid $q$);
SELECT pg_temp.expect_ok('U4 the vehicle let go may go to maintenance', $q$
    UPDATE fulfillment.vehicle SET status = 'MAINTENANCE' WHERE id = md5('qa99la:v:2')::uuid $q$);

\echo '--- the history of assignments (load_assignment)'
SELECT pg_temp.expect_ok('L1 an assignment with its vehicle and driver', $q$
    INSERT INTO fulfillment.load_assignment (id, load_id, action, vehicle_id, driver_user_id, vehicle_plate,
                                             driver_name, driver_phone, note, acted_by, acted_at)
    VALUES (md5('qa99la:la:1')::uuid, md5('qa99la:load:1')::uuid, 'ASSIGN', md5('qa99la:v:1')::uuid,
            pg_temp.driver('demo.taixe.hcm.1'), 'QL1-100.01', 'Tai', '0912000011', 'cổng 2',
            md5('demo:user:editor')::uuid, NOW()) $q$);
SELECT pg_temp.expect_fail_by('L2 an assignment without its vehicle', 'ck_load_assignment_assign', $q$
    INSERT INTO fulfillment.load_assignment (id, load_id, action, driver_user_id, driver_name, acted_by, acted_at)
    VALUES (gen_random_uuid(), md5('qa99la:load:1')::uuid, 'ASSIGN', pg_temp.driver('demo.taixe.hcm.1'), 'Tai',
            md5('demo:user:editor')::uuid, NOW()) $q$);
SELECT pg_temp.expect_fail_by('L3 an unassignment without a reason', 'ck_load_assignment_unassign', $q$
    INSERT INTO fulfillment.load_assignment (id, load_id, action, acted_by, acted_at, reason)
    VALUES (gen_random_uuid(), md5('qa99la:load:2')::uuid, 'UNASSIGN', md5('demo:user:editor')::uuid, NOW(), ' ') $q$);
SELECT pg_temp.expect_ok('L4 an unassignment with its reason', $q$
    INSERT INTO fulfillment.load_assignment (id, load_id, action, vehicle_id, driver_user_id, vehicle_plate,
                                             driver_name, reason, acted_by, acted_at)
    VALUES (gen_random_uuid(), md5('qa99la:load:2')::uuid, 'UNASSIGN', md5('qa99la:v:2')::uuid,
            pg_temp.driver('demo.taixe.hcm.2'), 'QL2-100.02', 'Lai', 'Xe hỏng', md5('demo:user:editor')::uuid,
            NOW()) $q$);
SELECT pg_temp.expect_fail_by('L5 an unknown action', 'ck_load_assignment_action', $q$
    INSERT INTO fulfillment.load_assignment (id, load_id, action, reason, acted_by, acted_at)
    VALUES (gen_random_uuid(), md5('qa99la:load:2')::uuid, 'BOOK', 'x', md5('demo:user:editor')::uuid, NOW()) $q$);
SELECT pg_temp.expect_fail_by('L6 the history rewritten', 'append', $q$
    UPDATE fulfillment.load_assignment SET note = 'x' WHERE id = md5('qa99la:la:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('L7 the history deleted', 'append', $q$
    DELETE FROM fulfillment.load_assignment WHERE id = md5('qa99la:la:1')::uuid $q$);

\echo '--- the trip code'
SELECT pg_temp.expect_true('C1 the counter is the trip codes'' counter',
    to_regclass('fulfillment.trip_code_counter') IS NOT NULL AND to_regclass('fulfillment.waybill_counter') IS NULL);
SELECT pg_temp.expect_true('C2 a trip code of 64 characters fits', (
    SELECT character_maximum_length = 64 FROM information_schema.columns
     WHERE table_schema = 'fulfillment' AND table_name = 'dispatch_load' AND column_name = 'code'));

ROLLBACK;
