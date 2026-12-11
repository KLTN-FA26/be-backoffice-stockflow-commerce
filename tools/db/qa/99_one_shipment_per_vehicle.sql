-- =============================================================================
-- Adversarial checks + happy paths: one shipment per vehicle (kltn-docs 09 §4.2 step 5, BR-15, BR-56; owner decision
-- XR-7, 11/12/2026; V20270330000100).
--
-- Each rule is attacked by the statement that breaks only it (expect_fail_by names the rule):
--   * a shipment is an active member of at most one trip that is not cancelled (tg_dispatch_load_shipment_check) -
--     put on a second trip, or a member's shipment changed to one already on a trip; a plan kept on the LP-3 model
--     (shipments_span_vehicles) may still list its shipment on its own trips;
--   * the LP-3 flag is never set on a plan, nor changed (tg_load_plan_shipments_span);
--   * a carton held by a plan changes shipment only to the one its plan member names (tg_package_in_load_plan);
--   * a held member moves only to a waiting shipment of the same order (tg_load_plan_package_check), and at commit
--     names its carton's shipment (tg_load_plan_package_shipment_agrees);
--   * the split as the application does it - the member first, then the carton - passes.
-- Needs the demo seed's warehouse HCM and a user. The fixtures are written with triggers off
-- (session_replication_role = replica): the CHECKs still hold. Rolled back at the end.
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

SELECT w.id AS hcm FROM warehouse.warehouse w WHERE w.prefix = 'HCM' \gset
SELECT u.id AS some_user FROM identity.app_user u ORDER BY u.id LIMIT 1 \gset

-- Fixtures: plan P (one shipment per vehicle) - vehicle 1 carries shipment S (carton c1), vehicle 2 shipment T (carton
-- c2) of the same order, both trips PLANNED; shipment U of another order waits outside any plan. Plan Q (kept on the
-- LP-3 model): shipment R on its trip 1, which left, and to go on its trip 2.
SET LOCAL session_replication_role = replica;
INSERT INTO fulfillment.load_plan (id, code, request_id, warehouse_id, source_type, selection_mode, status,
                                   calculated_at, confirmed_at, confirmed_by, consolidation_allowed, version, created_at,
                                   shipments_span_vehicles)
VALUES (md5('qa:osv:plan:P')::uuid, 'LP-QA-OSV-P', gen_random_uuid(), :'hcm', 'ORDER', 'SINGLE_TYPE', 'CONFIRMED',
        now(), now(), :'some_user', true, 0, now(), false),
       (md5('qa:osv:plan:Q')::uuid, 'LP-QA-OSV-Q', gen_random_uuid(), :'hcm', 'ORDER', 'SINGLE_TYPE', 'CONFIRMED',
        now(), now(), :'some_user', true, 0, now(), true);
INSERT INTO fulfillment.load_plan_vehicle (id, load_plan_id, seq, active, vehicle_type_id, vehicle_code, vehicle_kind,
                                           inner_length_mm, inner_width_mm, inner_height_mm, max_payload_kg)
SELECT md5('qa:osv:veh:' || p || s)::uuid, md5('qa:osv:plan:' || p)::uuid, s, true, gen_random_uuid(), 'TRUCK-QA',
       'TRUCK', 2000, 1000, 1000, 1000
  FROM (VALUES ('P'), ('Q')) plans(p), generate_series(1, 2) s;
INSERT INTO fulfillment.shipment (id, pack_id, order_id, status, code, warehouse_id, package_count, ready_at,
                                  created_at, created_by)
VALUES (md5('qa:osv:shp:S')::uuid, gen_random_uuid(), md5('qa:osv:order:1')::uuid, 'READY_TO_DISPATCH', 'QA-OSV-S1',
        :'hcm', 1, now(), now(), 'qa'),
       (md5('qa:osv:shp:T')::uuid, gen_random_uuid(), md5('qa:osv:order:1')::uuid, 'READY_TO_DISPATCH', 'QA-OSV-S2',
        :'hcm', 1, now(), now(), 'qa'),
       (md5('qa:osv:shp:U')::uuid, gen_random_uuid(), md5('qa:osv:order:2')::uuid, 'READY_TO_DISPATCH', 'QA-OSV-U1',
        :'hcm', 1, now(), now(), 'qa'),
       (md5('qa:osv:shp:R')::uuid, gen_random_uuid(), md5('qa:osv:order:3')::uuid, 'READY_TO_DISPATCH', 'QA-OSV-R1',
        :'hcm', 2, now(), now(), 'qa');
-- A real check session for the cartons: a carton inserted in this transaction has its pack key checked again when it
-- is updated (H4), even with the key unchanged, so the pack must exist.
INSERT INTO fulfillment.pack (id, pick_id, status, version, created_at)
VALUES (md5('qa:osv:pack')::uuid, gen_random_uuid(), 'PENDING', 0, now());
INSERT INTO fulfillment.package (id, pack_id, package_no, label_code, status, sealed_at, weight_kg, length_cm,
                                 width_cm, height_cm, shipment_id)
VALUES (md5('qa:osv:pkg:1')::uuid, md5('qa:osv:pack')::uuid, 1, 'QA-OSV-PKG-1', 'SEALED', now(), 10, 100, 100, 100,
        md5('qa:osv:shp:S')::uuid),
       (md5('qa:osv:pkg:2')::uuid, md5('qa:osv:pack')::uuid, 2, 'QA-OSV-PKG-2', 'SEALED', now(), 10, 100, 100, 100,
        md5('qa:osv:shp:T')::uuid);
INSERT INTO fulfillment.load_plan_package (id, load_plan_id, package_id, shipment_id, active, added_at)
VALUES (md5('qa:osv:member:1')::uuid, md5('qa:osv:plan:P')::uuid, md5('qa:osv:pkg:1')::uuid,
        md5('qa:osv:shp:S')::uuid, true, now()),
       (md5('qa:osv:member:2')::uuid, md5('qa:osv:plan:P')::uuid, md5('qa:osv:pkg:2')::uuid,
        md5('qa:osv:shp:T')::uuid, true, now());
INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, load_plan_vehicle_id, status, version,
                                       created_at)
VALUES (md5('qa:osv:trip:P1')::uuid, 'LD-QA-OSV-P1', gen_random_uuid(), :'hcm', md5('qa:osv:veh:P1')::uuid, 'PLANNED',
        0, now()),
       (md5('qa:osv:trip:P2')::uuid, 'LD-QA-OSV-P2', gen_random_uuid(), :'hcm', md5('qa:osv:veh:P2')::uuid, 'PLANNED',
        0, now()),
       (md5('qa:osv:trip:Q2')::uuid, 'LD-QA-OSV-Q2', gen_random_uuid(), :'hcm', md5('qa:osv:veh:Q2')::uuid, 'PLANNED',
        0, now());
INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, load_plan_vehicle_id, vehicle_plate, status,
                                       booked_at, loading_started_at, dispatched_at, dispatched_by,
                                       carrier_representative, shipment_count, package_count, waybill_no, version,
                                       created_at)
VALUES (md5('qa:osv:trip:Q1')::uuid, 'LD-QA-OSV-Q1', gen_random_uuid(), :'hcm', md5('qa:osv:veh:Q1')::uuid,
        '51C-QA', 'DISPATCHED', now(), now(), now(), :'some_user', 'Tai', 1, 1, 'WB-QA-OSV-Q1', 0, now());
INSERT INTO fulfillment.dispatch_load_shipment (id, load_id, shipment_id, active, added_at, added_by)
VALUES (gen_random_uuid(), md5('qa:osv:trip:P1')::uuid, md5('qa:osv:shp:S')::uuid, true, now(), :'some_user'),
       (md5('qa:osv:member:P2T')::uuid, md5('qa:osv:trip:P2')::uuid, md5('qa:osv:shp:T')::uuid, true, now(),
        :'some_user'),
       (gen_random_uuid(), md5('qa:osv:trip:Q1')::uuid, md5('qa:osv:shp:R')::uuid, true, now(), :'some_user');
SET LOCAL session_replication_role = origin;

\echo '--- one shipment per live trip (tg_dispatch_load_shipment_check)'
SELECT pg_temp.expect_fail_by('O1 vehicle 1''s shipment put on vehicle 2''s trip too', 'tg_dispatch_load_shipment_check',
    format($q$INSERT INTO fulfillment.dispatch_load_shipment (id, load_id, shipment_id, active, added_at, added_by)
              VALUES (gen_random_uuid(), md5('qa:osv:trip:P2')::uuid, md5('qa:osv:shp:S')::uuid, true, now(), %L)$q$,
           :'some_user'));
SELECT pg_temp.expect_fail_by('O2 a trip member''s shipment changed to one already on another trip',
    'tg_dispatch_load_shipment_check', $q$
    UPDATE fulfillment.dispatch_load_shipment SET shipment_id = md5('qa:osv:shp:S')::uuid
     WHERE id = md5('qa:osv:member:P2T')::uuid
$q$);
SELECT pg_temp.expect_ok('O3 a plan kept on the LP-3 model lists its shipment on its own second trip', format($q$
    INSERT INTO fulfillment.dispatch_load_shipment (id, load_id, shipment_id, active, added_at, added_by)
    VALUES (gen_random_uuid(), md5('qa:osv:trip:Q2')::uuid, md5('qa:osv:shp:R')::uuid, true, now(), %L)$q$,
    :'some_user'));
SELECT pg_temp.expect_ok('O4 a shipment taken off its trip', format($q$
    UPDATE fulfillment.dispatch_load_shipment SET active = false, removed_at = now(), removed_by = %L
     WHERE id = md5('qa:osv:member:P2T')::uuid$q$, :'some_user'));
SELECT pg_temp.expect_ok('O5 ... and back on the same trip once nothing else carries it', $q$
    UPDATE fulfillment.dispatch_load_shipment SET active = true, removed_at = NULL, removed_by = NULL
     WHERE id = md5('qa:osv:member:P2T')::uuid
$q$);

\echo '--- the LP-3 flag (tg_load_plan_shipments_span)'
SELECT pg_temp.expect_fail_by('F1 a plan put on the LP-3 model', 'tg_load_plan_shipments_span', $q$
    UPDATE fulfillment.load_plan SET shipments_span_vehicles = true WHERE id = md5('qa:osv:plan:P')::uuid
$q$);
SELECT pg_temp.expect_fail_by('F2 a plan taken off the LP-3 model', 'tg_load_plan_shipments_span', $q$
    UPDATE fulfillment.load_plan SET shipments_span_vehicles = false WHERE id = md5('qa:osv:plan:Q')::uuid
$q$);
SELECT pg_temp.expect_fail_by('F3 a new plan born on the LP-3 model', 'tg_load_plan_shipments_span', format($q$
    INSERT INTO fulfillment.load_plan (id, code, request_id, warehouse_id, source_type, selection_mode, status,
                                       consolidation_allowed, version, created_at, shipments_span_vehicles)
    VALUES (gen_random_uuid(), 'LP-QA-OSV-N', gen_random_uuid(), %L, 'ORDER', 'SINGLE_TYPE', 'DRAFT', true, 0, now(),
            true)$q$, :'hcm'));

\echo '--- a held carton and its plan member (tg_package_in_load_plan, tg_load_plan_package_check, *_agrees)'
SELECT pg_temp.expect_fail_by('H1 a held carton moved to another shipment without its plan member',
    'tg_package_in_load_plan', $q$
    UPDATE fulfillment.package SET shipment_id = md5('qa:osv:shp:T')::uuid WHERE id = md5('qa:osv:pkg:1')::uuid
$q$);
SELECT pg_temp.expect_fail_by('H2 a held member moved to a shipment of another order', 'tg_load_plan_package_check', $q$
    UPDATE fulfillment.load_plan_package SET shipment_id = md5('qa:osv:shp:U')::uuid
     WHERE id = md5('qa:osv:member:1')::uuid
$q$);
SELECT pg_temp.expect_fail_by('H3 a held member moved alone: at commit it names another shipment than its carton',
    'tg_load_plan_package_shipment_agrees', $q$
    UPDATE fulfillment.load_plan_package SET shipment_id = md5('qa:osv:shp:T')::uuid
     WHERE id = md5('qa:osv:member:1')::uuid
$q$);
DO $$
BEGIN
    -- The split as ShipmentsPerVehicle writes it: the plan member first, then its carton.
    UPDATE fulfillment.load_plan_package SET shipment_id = md5('qa:osv:shp:T')::uuid
     WHERE id = md5('qa:osv:member:1')::uuid;
    UPDATE fulfillment.package SET shipment_id = md5('qa:osv:shp:T')::uuid WHERE id = md5('qa:osv:pkg:1')::uuid;
    SET CONSTRAINTS ALL IMMEDIATE;
    SET CONSTRAINTS ALL DEFERRED;
    RAISE NOTICE 'ok    H4 a held member moved to a waiting shipment of the same order, then its carton';
EXCEPTION WHEN OTHERS THEN
    RAISE EXCEPTION 'FAIL  H4: %', SQLERRM;
END $$;
SELECT pg_temp.expect_fail_by('H5 a carton''s status still frozen while held', 'tg_package_in_load_plan', $q$
    UPDATE fulfillment.package SET status = 'VOIDED', voided_at = now() WHERE id = md5('qa:osv:pkg:2')::uuid
$q$);

ROLLBACK;
