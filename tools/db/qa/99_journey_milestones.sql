-- =============================================================================
-- Adversarial checks + happy paths: the journey milestones the driver taps and "Về kho" (kltn-docs 09 §4.5, §5.2,
-- BR-51, BR-55, GT-16; V20270330000100, V20270330000200).
--
-- Each rule is attacked by the statement that breaks only it (expect_fail_by names the rule): the milestones of before
-- (PICKED_UP, IN_TRANSIT) are not written again; a milestone of the journey only on a trip that is out (DISPATCHED);
-- ARRIVED and RETURNED only after DEPARTED; ARRIVED names a shipment on the trip with no outcome yet, once per
-- shipment; DEPARTED and RETURNED once per trip; RETURNED only once no shipment on the trip waits for its outcome; a new
-- milestone names who tapped it and no carrier time, one entered on behalf a note (tg_tracking_milestone_journey,
-- ck_tracking_milestone_*, uk_tracking_milestone, uk_tracking_milestone_arrived); RETURNED and COMPLETED stand
-- together, COMPLETED only from DISPATCHED and final (tg_tracking_milestone_returned, tg_dispatch_load_completed,
-- ck_dispatch_load_completed); a trip of before (no driver) is completed only on behalf; the vehicle and the driver of
-- a COMPLETED trip take another trip (BR-49); milestones are append-only.
-- Needs the demo seed's editor, warehouse HCM, vehicle type TRUCK-2T5, drivers demo.taixe.hcm.1 / .2 with their
-- profiles at HCM, and one order. Rolled back at the end.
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

-- Not called username: in a SQL function the column of that name would win and match every account.
CREATE FUNCTION pg_temp.driver(wanted TEXT) RETURNS uuid LANGUAGE sql STABLE AS
$$ SELECT u.id FROM identity.app_user u WHERE u.username = wanted $$;

-- Fixtures, written as the application would have left them (the handover's own checks are 99_load_assignment's and
-- 99_handover_documents'): a confirmed plan of HCM with two TRUCK-2T5 vehicles; trip 1 DISPATCHED with vehicle 1 and
-- driver demo.taixe.hcm.1, carrying shipments 1 and 2; trip 2 ASSIGNED with vehicle 2 and driver demo.taixe.hcm.2; a
-- trip of before (plate and waybill number, no driver) DISPATCHED with shipment 3.
SET LOCAL session_replication_role = replica;
INSERT INTO fulfillment.load_plan (id, code, request_id, warehouse_id, status, calculated_at, confirmed_at, confirmed_by,
                                   consolidation_allowed)
VALUES (md5('qa99j:plan')::uuid, 'LP-QA-99J', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'CONFIRMED', NOW(), NOW(),
        md5('demo:user:editor')::uuid, TRUE);
INSERT INTO fulfillment.load_plan_vehicle (id, load_plan_id, seq, vehicle_type_id, vehicle_code, vehicle_kind,
                                           inner_length_mm, inner_width_mm, inner_height_mm, max_payload_kg)
SELECT md5('qa99j:pv:' || n)::uuid, md5('qa99j:plan')::uuid, n, t.id, t.code, t.kind, t.inner_length_mm,
       t.inner_width_mm, t.inner_height_mm, t.max_payload_kg
  FROM fulfillment.vehicle_type t CROSS JOIN generate_series(1, 2) AS n WHERE t.code = 'TRUCK-2T5';
INSERT INTO fulfillment.vehicle (id, plate, plate_key, vehicle_type_id, warehouse_id, status)
SELECT md5('qa99j:v:' || n)::uuid, 'QJ' || n || '-100.0' || n, 'QJ' || n || '1000' || n, t.id,
       md5('demo:wh:HCM')::uuid, 'AVAILABLE'
  FROM fulfillment.vehicle_type t CROSS JOIN generate_series(1, 2) AS n WHERE t.code = 'TRUCK-2T5';
INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, status, load_plan_vehicle_id, vehicle_id,
                                       driver_user_id, assigned_at, assigned_by, vehicle_plate, driver_name,
                                       loading_started_at, dispatched_at, dispatched_by, shipment_count, package_count)
VALUES (md5('qa99j:load:1')::uuid, 'SFC-QA-J-1', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'DISPATCHED',
        md5('qa99j:pv:1')::uuid, md5('qa99j:v:1')::uuid, pg_temp.driver('demo.taixe.hcm.1'), NOW() - INTERVAL '3 hours',
        md5('demo:user:editor')::uuid, 'QJ1-100.01', 'Tai', NOW() - INTERVAL '2 hours', NOW() - INTERVAL '2 hours',
        md5('demo:user:editor')::uuid, 2, 2),
       (md5('qa99j:load:2')::uuid, 'SFC-QA-J-2', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'ASSIGNED',
        md5('qa99j:pv:2')::uuid, md5('qa99j:v:2')::uuid, pg_temp.driver('demo.taixe.hcm.2'), NOW(),
        md5('demo:user:editor')::uuid, 'QJ2-100.02', 'Lai', NULL, NULL, NULL, 0, 0);
INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, status, vehicle_plate, driver_name, waybill_no,
                                       booked_at, loading_started_at, dispatched_at, dispatched_by, shipment_count,
                                       package_count)
VALUES (md5('qa99j:load:old')::uuid, 'LD-QA-99J', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'DISPATCHED',
        '51C-999.99', 'Lý Văn Tài', 'WB-QA-99J', NOW() - INTERVAL '2 days', NOW() - INTERVAL '1 day',
        NOW() - INTERVAL '1 day', md5('demo:user:editor')::uuid, 1, 1);
INSERT INTO fulfillment.shipment (id, order_id, status, code, warehouse_id, ready_at, handed_over_at, handed_over_by,
                                  load_id, created_at)
SELECT md5('qa99j:s:' || n)::uuid, (SELECT o.id FROM ordering.customer_order o ORDER BY o.id LIMIT 1), 'HANDED_OVER',
       'SO-QA-99J-S' || n, md5('demo:wh:HCM')::uuid, NOW() - INTERVAL '1 day', NOW() - INTERVAL '2 hours',
       md5('demo:user:editor')::uuid, CASE WHEN n = 3 THEN md5('qa99j:load:old')::uuid ELSE md5('qa99j:load:1')::uuid END,
       NOW() - INTERVAL '1 day'
  FROM generate_series(1, 3) AS n;
INSERT INTO fulfillment.dispatch_load_shipment (id, load_id, shipment_id, active, added_at, added_by)
SELECT gen_random_uuid(), CASE WHEN n = 3 THEN md5('qa99j:load:old')::uuid ELSE md5('qa99j:load:1')::uuid END,
       md5('qa99j:s:' || n)::uuid, TRUE, NOW() - INTERVAL '1 day', md5('demo:user:editor')::uuid
  FROM generate_series(1, 3) AS n;
SET LOCAL session_replication_role = origin;

\echo '--- the milestones of before are read-only'
SELECT pg_temp.expect_fail_by('M1 a new PICKED_UP', 'tg_tracking_milestone_journey', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, carrier_reported_at, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99j:load:old')::uuid, 'PICKED_UP', NOW(), NOW(), md5('demo:user:editor')::uuid) $q$);
SELECT pg_temp.expect_fail_by('M2 a new IN_TRANSIT', 'tg_tracking_milestone_journey', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, carrier_reported_at, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99j:load:old')::uuid, 'IN_TRANSIT', NOW(), NOW(), md5('demo:user:editor')::uuid) $q$);
SELECT pg_temp.expect_fail_by('M3 an unknown milestone', 'ck_tracking_milestone_kind', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99j:load:1')::uuid, 'DELIVERED', NOW(), md5('demo:user:editor')::uuid) $q$);

\echo '--- DEPARTED (BR-51): the trip is out, once, tapped by someone, no carrier time'
SELECT pg_temp.expect_fail_by('D1 DEPARTED of a trip not handed over (ASSIGNED)', 'tg_tracking_milestone_journey', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99j:load:2')::uuid, 'DEPARTED', NOW(), pg_temp.driver('demo.taixe.hcm.2')) $q$);
SELECT pg_temp.expect_fail_by('D2 ARRIVED before DEPARTED', 'tg_tracking_milestone_journey', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, shipment_id, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99j:load:1')::uuid, 'ARRIVED', md5('qa99j:s:1')::uuid, NOW(),
            pg_temp.driver('demo.taixe.hcm.1')) $q$);
SELECT pg_temp.expect_fail_by('D3 RETURNED before DEPARTED', 'tg_tracking_milestone_journey', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99j:load:1')::uuid, 'RETURNED', NOW(), pg_temp.driver('demo.taixe.hcm.1')) $q$);
SELECT pg_temp.expect_fail_by('D4 DEPARTED naming a shipment', 'ck_tracking_milestone_shipment', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, shipment_id, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99j:load:1')::uuid, 'DEPARTED', md5('qa99j:s:1')::uuid, NOW(),
            pg_temp.driver('demo.taixe.hcm.1')) $q$);
SELECT pg_temp.expect_fail_by('D5 DEPARTED with a carrier''s time', 'ck_tracking_milestone_reported', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, carrier_reported_at, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99j:load:1')::uuid, 'DEPARTED', NOW(), NOW(),
            pg_temp.driver('demo.taixe.hcm.1')) $q$);
SELECT pg_temp.expect_fail_by('D6 DEPARTED tapped by nobody', 'ck_tracking_milestone_recorder', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at)
    VALUES (gen_random_uuid(), md5('qa99j:load:1')::uuid, 'DEPARTED', NOW()) $q$);
SELECT pg_temp.expect_fail_by('D7 entered on behalf without a note (GT-16)', 'ck_tracking_milestone_on_behalf', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by, entered_on_behalf,
                                                note)
    VALUES (gen_random_uuid(), md5('qa99j:load:1')::uuid, 'DEPARTED', NOW(), md5('demo:user:editor')::uuid, TRUE,
            ' ') $q$);
SELECT pg_temp.expect_ok('D8 DEPARTED tapped by the driver', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by)
    VALUES (md5('qa99j:m:departed')::uuid, md5('qa99j:load:1')::uuid, 'DEPARTED', NOW(),
            pg_temp.driver('demo.taixe.hcm.1')) $q$);
SELECT pg_temp.expect_fail_by('D9 DEPARTED twice', 'uk_tracking_milestone', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99j:load:1')::uuid, 'DEPARTED', NOW(), pg_temp.driver('demo.taixe.hcm.1')) $q$);

\echo '--- ARRIVED: a shipment on the trip, with no outcome yet, once'
-- The row trigger runs before the CHECK, so it is the one that answers here; ck_tracking_milestone_shipment stays the
-- second statement of the rule (D4 shows it alone, on a DEPARTED naming a shipment).
SELECT pg_temp.expect_fail_by('A1 ARRIVED naming no shipment', 'tg_tracking_milestone_journey', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99j:load:1')::uuid, 'ARRIVED', NOW(), pg_temp.driver('demo.taixe.hcm.1')) $q$);
SELECT pg_temp.expect_fail_by('A2 ARRIVED for a shipment of another trip', 'tg_tracking_milestone_journey', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, shipment_id, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99j:load:1')::uuid, 'ARRIVED', md5('qa99j:s:3')::uuid, NOW(),
            pg_temp.driver('demo.taixe.hcm.1')) $q$);
SELECT pg_temp.expect_ok('A3 ARRIVED at shipment 1', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, shipment_id, recorded_at, recorded_by)
    VALUES (md5('qa99j:m:arrived1')::uuid, md5('qa99j:load:1')::uuid, 'ARRIVED', md5('qa99j:s:1')::uuid, NOW(),
            pg_temp.driver('demo.taixe.hcm.1')) $q$);
SELECT pg_temp.expect_fail_by('A4 ARRIVED at shipment 1 again (no redelivery on the spot)', 'uk_tracking_milestone_arrived', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, shipment_id, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99j:load:1')::uuid, 'ARRIVED', md5('qa99j:s:1')::uuid, NOW(),
            pg_temp.driver('demo.taixe.hcm.1')) $q$);

\echo '--- RETURNED and COMPLETED (BR-55)'
SELECT pg_temp.expect_fail_by('R1 back while shipments wait for their outcome', 'tg_tracking_milestone_journey', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99j:load:1')::uuid, 'RETURNED', NOW(), pg_temp.driver('demo.taixe.hcm.1')) $q$);
-- Both shipments get their outcome (written as the outcome service would; its own checks are elsewhere).
SET LOCAL session_replication_role = replica;
UPDATE fulfillment.shipment SET status = 'DELIVERY_FAILED', failure_reason = 'CUSTOMER_ABSENT', outcome_at = NOW()
 WHERE id IN (md5('qa99j:s:1')::uuid, md5('qa99j:s:2')::uuid);
SET LOCAL session_replication_role = origin;
SELECT pg_temp.expect_fail_by('R2 ARRIVED at a shipment that has its outcome', 'tg_tracking_milestone_journey', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, shipment_id, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99j:load:1')::uuid, 'ARRIVED', md5('qa99j:s:2')::uuid, NOW(),
            pg_temp.driver('demo.taixe.hcm.1')) $q$);
SELECT pg_temp.expect_fail_by('R3 COMPLETED without its RETURNED milestone', 'tg_dispatch_load_completed', $q$
    UPDATE fulfillment.dispatch_load SET status = 'COMPLETED', completed_at = NOW(),
           completed_by = pg_temp.driver('demo.taixe.hcm.1')
     WHERE id = md5('qa99j:load:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('R4 RETURNED with the trip left DISPATCHED', 'tg_tracking_milestone_returned', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99j:load:1')::uuid, 'RETURNED', NOW(), pg_temp.driver('demo.taixe.hcm.1')) $q$);
SELECT pg_temp.expect_fail_by('R5 COMPLETED without who', 'ck_dispatch_load_completed', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99j:load:1')::uuid, 'RETURNED', NOW(), pg_temp.driver('demo.taixe.hcm.1'));
    UPDATE fulfillment.dispatch_load SET status = 'COMPLETED', completed_at = NOW()
     WHERE id = md5('qa99j:load:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('R6 COMPLETED before it left', 'ck_dispatch_load_completed', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99j:load:1')::uuid, 'RETURNED', NOW(), pg_temp.driver('demo.taixe.hcm.1'));
    UPDATE fulfillment.dispatch_load SET status = 'COMPLETED', completed_at = NOW() - INTERVAL '1 day',
           completed_by = pg_temp.driver('demo.taixe.hcm.1')
     WHERE id = md5('qa99j:load:1')::uuid $q$);
SELECT pg_temp.expect_ok('R7 back at the warehouse: RETURNED and COMPLETED together', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by)
    VALUES (md5('qa99j:m:returned')::uuid, md5('qa99j:load:1')::uuid, 'RETURNED', NOW(),
            pg_temp.driver('demo.taixe.hcm.1'));
    UPDATE fulfillment.dispatch_load SET status = 'COMPLETED', completed_at = NOW(),
           completed_by = pg_temp.driver('demo.taixe.hcm.1'), version = version + 1
     WHERE id = md5('qa99j:load:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('R8 RETURNED twice', 'tg_tracking_milestone_journey', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99j:load:1')::uuid, 'RETURNED', NOW(), pg_temp.driver('demo.taixe.hcm.1')) $q$);
SELECT pg_temp.expect_fail_by('R9 COMPLETED is final', 'tg_dispatch_load_completed', $q$
    UPDATE fulfillment.dispatch_load SET status = 'DISPATCHED', completed_at = NULL, completed_by = NULL
     WHERE id = md5('qa99j:load:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('R10 a trip born COMPLETED', 'tg_dispatch_load_completed', $q$
    INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, status, vehicle_plate, dispatched_at,
                                           dispatched_by, shipment_count, package_count, completed_at, completed_by)
    VALUES (gen_random_uuid(), 'SFC-QA-J-9', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'COMPLETED', '51C-1',
            NOW(), md5('demo:user:editor')::uuid, 1, 1, NOW(), md5('demo:user:editor')::uuid) $q$);
SELECT pg_temp.expect_fail_by('R11 on behalf on a trip not completed', 'ck_dispatch_load_completed', $q$
    UPDATE fulfillment.dispatch_load SET completed_on_behalf = TRUE WHERE id = md5('qa99j:load:2')::uuid $q$);
SELECT pg_temp.expect_ok('R12 the vehicle and the driver of a COMPLETED trip take another trip (BR-49)', $q$
    UPDATE fulfillment.dispatch_load SET vehicle_id = md5('qa99j:v:1')::uuid,
           driver_user_id = pg_temp.driver('demo.taixe.hcm.1'), vehicle_plate = 'QJ1-100.01', driver_name = 'Tai'
     WHERE id = md5('qa99j:load:2')::uuid $q$);

\echo '--- a trip of before, completed by the warehouse manager on the driver''s behalf (q3, GT-16)'
SELECT pg_temp.expect_ok('B1 DEPARTED entered on behalf, with why', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by, entered_on_behalf,
                                                note)
    VALUES (gen_random_uuid(), md5('qa99j:load:old')::uuid, 'DEPARTED', NOW(), md5('demo:user:editor')::uuid, TRUE,
            'Xe đi trước khi có app') $q$);
SET LOCAL session_replication_role = replica;
UPDATE fulfillment.shipment SET status = 'DELIVERY_FAILED', failure_reason = 'REFUSED', outcome_at = NOW()
 WHERE id = md5('qa99j:s:3')::uuid;
SET LOCAL session_replication_role = origin;
SELECT pg_temp.expect_fail_by('B2 a trip with no driver completed not on behalf', 'ck_dispatch_load_completed', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by, entered_on_behalf,
                                                note)
    VALUES (gen_random_uuid(), md5('qa99j:load:old')::uuid, 'RETURNED', NOW(), md5('demo:user:editor')::uuid, TRUE,
            'Xe đã về');
    UPDATE fulfillment.dispatch_load SET status = 'COMPLETED', completed_at = NOW(),
           completed_by = md5('demo:user:editor')::uuid
     WHERE id = md5('qa99j:load:old')::uuid $q$);
SELECT pg_temp.expect_ok('B3 ... and on behalf', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by, entered_on_behalf,
                                                note)
    VALUES (gen_random_uuid(), md5('qa99j:load:old')::uuid, 'RETURNED', NOW(), md5('demo:user:editor')::uuid, TRUE,
            'Xe đã về');
    UPDATE fulfillment.dispatch_load SET status = 'COMPLETED', completed_at = NOW(),
           completed_by = md5('demo:user:editor')::uuid, completed_on_behalf = TRUE
     WHERE id = md5('qa99j:load:old')::uuid $q$);

\echo '--- append-only'
SELECT pg_temp.expect_fail_by('X1 a milestone rewritten', 'append', $q$
    UPDATE fulfillment.tracking_milestone SET recorded_at = NOW() - INTERVAL '1 hour'
     WHERE id = md5('qa99j:m:departed')::uuid $q$);
SELECT pg_temp.expect_fail_by('X2 a milestone deleted', 'append', $q$
    DELETE FROM fulfillment.tracking_milestone WHERE id = md5('qa99j:m:arrived1')::uuid $q$);
SELECT pg_temp.expect_true('X3 the journey of trip 1: DEPARTED, ARRIVED, RETURNED, nothing else', (
    SELECT array_agg(milestone::text ORDER BY milestone) = ARRAY['ARRIVED', 'DEPARTED', 'RETURNED']
      FROM fulfillment.tracking_milestone WHERE load_id = md5('qa99j:load:1')::uuid));

ROLLBACK;
\echo 'PASS 99_journey_milestones'
