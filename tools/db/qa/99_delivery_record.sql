-- =============================================================================
-- Adversarial checks + happy paths: the driver's delivery record by carton, its photos and the transport incidents
-- (kltn-docs 09 §4.3 steps 1-5, 9; BR-28, BR-46, BR-50, BR-52, BR-53, BR-55; delivery round P5; V20270331000100 ...
-- V20270331000500).
--
-- Each rule is attacked by the statement that breaks only it (expect_fail_by names the rule): one record per shipment,
-- written while the shipment is HANDED_OVER on a trip that is out, after its ARRIVED milestone, never with a reason of
-- before (LOST / DAMAGED / LATE), OTHER with a note, on behalf with a note, append-only (tg_delivery_record_check,
-- uk_delivery_record_shipment, ck_delivery_record_*, tg_delivery_record_append_only); a shipment leaves HANDED_OVER for
-- an outcome only beside its record (tg_shipment_outcome_recorded) and never fails with a reason of before
-- (tg_shipment_failure_reason_retired); at commit the record is complete (tg_delivery_record_complete): 1-5 proofs of a
-- delivery, 1-5 photos of a failure, every carton on the vehicle once with an exception or a refusal of the whole,
-- one received and one refused or missing, a photo per refused carton, an incident per missing or damaged carton; a
-- carton row is of its shipment, its criterion of the contract (ck_shipment_carton_outcome_refusal,
-- tg_shipment_carton_outcome_check); a photo names the row its kind is about (ck_delivery_photo_owner); an incident is
-- of a trip that left, its cartons the trip's, never deleted (tg_transport_incident_check,
-- tg_transport_incident_package_check); the order's shipment line keeps cartons received only when delivered with
-- exceptions (tg_order_shipment_line_received).
-- Needs the demo seed's editor, warehouse HCM, vehicle type TRUCK-2T5, driver demo.taixe.hcm.1 with its profile at HCM,
-- and one order. Rolled back at the end.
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

-- Not called username: in a SQL function the column of that name would win and match every account.
CREATE FUNCTION pg_temp.driver(wanted TEXT) RETURNS uuid LANGUAGE sql STABLE AS
$$ SELECT u.id FROM identity.app_user u WHERE u.username = wanted $$;

-- Fixtures, as the application would have left them (the handover's and the journey's own checks are elsewhere): a
-- confirmed plan of HCM with one TRUCK-2T5 vehicle; its trip DISPATCHED with driver demo.taixe.hcm.1, DEPARTED,
-- carrying shipments 1-5 HANDED_OVER and ARRIVED (shipment 5 not arrived) and shipment 6 READY_TO_DISPATCH (LP-3);
-- two parcels each, placed on the vehicle; a trip 2 ASSIGNED (driver demo.taixe.hcm.2).
SET LOCAL session_replication_role = replica;
INSERT INTO fulfillment.load_plan (id, code, request_id, warehouse_id, status, calculated_at, confirmed_at, confirmed_by,
                                   consolidation_allowed)
VALUES (md5('qa99d:plan')::uuid, 'LP-QA-99D', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'CONFIRMED', NOW(), NOW(),
        md5('demo:user:editor')::uuid, TRUE);
INSERT INTO fulfillment.load_plan_vehicle (id, load_plan_id, seq, vehicle_type_id, vehicle_code, vehicle_kind,
                                           inner_length_mm, inner_width_mm, inner_height_mm, max_payload_kg)
SELECT md5('qa99d:pv:' || n)::uuid, md5('qa99d:plan')::uuid, n, t.id, t.code, t.kind, t.inner_length_mm,
       t.inner_width_mm, t.inner_height_mm, t.max_payload_kg
  FROM fulfillment.vehicle_type t CROSS JOIN generate_series(1, 2) AS n WHERE t.code = 'TRUCK-2T5';
INSERT INTO fulfillment.vehicle (id, plate, plate_key, vehicle_type_id, warehouse_id, status)
SELECT md5('qa99d:v:' || n)::uuid, 'QD' || n || '-100.0' || n, 'QD' || n || '1000' || n, t.id,
       md5('demo:wh:HCM')::uuid, 'AVAILABLE'
  FROM fulfillment.vehicle_type t CROSS JOIN generate_series(1, 2) AS n WHERE t.code = 'TRUCK-2T5';
INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, status, load_plan_vehicle_id, vehicle_id,
                                       driver_user_id, assigned_at, assigned_by, vehicle_plate, driver_name,
                                       loading_started_at, dispatched_at, dispatched_by, shipment_count, package_count)
VALUES (md5('qa99d:load:1')::uuid, 'SFC-QA-D-1', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'DISPATCHED',
        md5('qa99d:pv:1')::uuid, md5('qa99d:v:1')::uuid, pg_temp.driver('demo.taixe.hcm.1'), NOW() - INTERVAL '3 hours',
        md5('demo:user:editor')::uuid, 'QD1-100.01', 'Tai', NOW() - INTERVAL '2 hours', NOW() - INTERVAL '2 hours',
        md5('demo:user:editor')::uuid, 6, 12),
       (md5('qa99d:load:2')::uuid, 'SFC-QA-D-2', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'ASSIGNED',
        md5('qa99d:pv:2')::uuid, md5('qa99d:v:2')::uuid, pg_temp.driver('demo.taixe.hcm.2'), NOW() - INTERVAL '1 hour',
        md5('demo:user:editor')::uuid, 'QD2-100.02', 'Tai 2', NULL, NULL, NULL, 0, 0);
INSERT INTO fulfillment.shipment (id, order_id, status, code, warehouse_id, ready_at, handed_over_at, handed_over_by,
                                  load_id, package_count, created_at)
SELECT md5('qa99d:s:' || n)::uuid, (SELECT o.id FROM ordering.customer_order o ORDER BY o.id LIMIT 1),
       CASE WHEN n = 6 THEN 'READY_TO_DISPATCH' ELSE 'HANDED_OVER' END, 'SO-QA-99D-S' || n, md5('demo:wh:HCM')::uuid,
       NOW() - INTERVAL '1 day', CASE WHEN n = 6 THEN NULL ELSE NOW() - INTERVAL '2 hours' END,
       CASE WHEN n = 6 THEN NULL ELSE md5('demo:user:editor')::uuid END,
       CASE WHEN n = 6 THEN NULL ELSE md5('qa99d:load:1')::uuid END, 2, NOW() - INTERVAL '1 day'
  FROM generate_series(1, 6) AS n;
INSERT INTO fulfillment.dispatch_load_shipment (id, load_id, shipment_id, active, added_at, added_by)
SELECT gen_random_uuid(), md5('qa99d:load:1')::uuid, md5('qa99d:s:' || n)::uuid, TRUE, NOW() - INTERVAL '1 day',
       md5('demo:user:editor')::uuid
  FROM generate_series(1, 6) AS n;
INSERT INTO fulfillment.package (id, pack_id, package_no, label_code, status, sealed_at, sealed_by, weight_kg,
                                 length_cm, width_cm, height_cm, shipment_id, created_at)
SELECT md5('qa99d:p:' || n || ':' || k)::uuid, md5('qa99d:pack:' || n)::uuid, k, 'PKG-QA-99D-' || n || '-' || k,
       'SEALED', NOW() - INTERVAL '1 day', md5('demo:user:editor')::uuid, 8, 60, 40, 50, md5('qa99d:s:' || n)::uuid,
       NOW() - INTERVAL '1 day'
  FROM generate_series(1, 6) AS n CROSS JOIN generate_series(1, 2) AS k;
INSERT INTO fulfillment.load_placement (id, load_plan_id, load_plan_vehicle_id, package_id, x_mm, y_mm, z_mm, w_mm,
                                        h_mm, d_mm, orientation)
SELECT gen_random_uuid(), md5('qa99d:plan')::uuid, md5('qa99d:pv:1')::uuid, md5('qa99d:p:' || n || ':' || k)::uuid,
       (n * 2 + k) * 700, 0, 0, 600, 500, 400, 0
  FROM generate_series(1, 6) AS n CROSS JOIN generate_series(1, 2) AS k;
INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, shipment_id, recorded_at, recorded_by)
VALUES (md5('qa99d:m:departed')::uuid, md5('qa99d:load:1')::uuid, 'DEPARTED', NULL, NOW() - INTERVAL '90 minutes',
        pg_temp.driver('demo.taixe.hcm.1'));
INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, shipment_id, recorded_at, recorded_by)
SELECT md5('qa99d:m:arrived:' || n)::uuid, md5('qa99d:load:1')::uuid, 'ARRIVED', md5('qa99d:s:' || n)::uuid,
       NOW() - INTERVAL '30 minutes', pg_temp.driver('demo.taixe.hcm.1')
  FROM generate_series(1, 4) AS n;
SET LOCAL session_replication_role = origin;

-- A record of shipment n, as the driver writes it first (the columns a statement does not attack).
CREATE FUNCTION pg_temp.record(n INT, outcome TEXT, reason TEXT, note TEXT) RETURNS TEXT LANGUAGE sql IMMUTABLE AS $$
SELECT format('INSERT INTO fulfillment.delivery_record (id, shipment_id, load_id, arrived_milestone_id, result, '
              'failure_reason, failure_note, delivered_on, recorded_by, recorded_at) VALUES (md5(%L)::uuid, '
              'md5(%L)::uuid, md5(%L)::uuid, md5(%L)::uuid, %L, %L, %L, %s, pg_temp.driver(%L), NOW())',
              'qa99d:r:' || n, 'qa99d:s:' || n, 'qa99d:load:1', 'qa99d:m:arrived:' || n, outcome, reason, note,
              CASE WHEN outcome = 'FAILED' THEN 'NULL' ELSE 'CURRENT_DATE' END, 'demo.taixe.hcm.1')
$$;
-- A file row (a proof of delivery of record n, or a photo of kind k about the row named).
CREATE FUNCTION pg_temp.pod(n INT, k INT) RETURNS TEXT LANGUAGE sql IMMUTABLE AS $$
SELECT format('INSERT INTO fulfillment.shipment_pod_file (id, shipment_id, storage_key, file_name, content_type, '
              'size_bytes, uploaded_by, uploaded_at, delivery_record_id) VALUES (gen_random_uuid(), md5(%L)::uuid, %L, '
              '%L, ''image/jpeg'', 100, md5(''demo:user:editor'')::uuid, NOW(), md5(%L)::uuid)',
              'qa99d:s:' || n, 'documents/qa99d/pod-' || n || '-' || k || '.jpg', 'bien-ban-' || k || '.jpg',
              'qa99d:r:' || n)
$$;
CREATE FUNCTION pg_temp.photo(kind TEXT, owner TEXT, k INT) RETURNS TEXT LANGUAGE sql IMMUTABLE AS $$
SELECT format('INSERT INTO fulfillment.delivery_photo (id, kind, delivery_record_id, carton_outcome_id, incident_id, '
              'storage_key, file_name, content_type, size_bytes, uploaded_by, uploaded_at) VALUES (gen_random_uuid(), '
              '%L, %s, %s, %s, %L, ''anh.jpg'', ''image/jpeg'', 100, md5(''demo:user:editor'')::uuid, NOW())', kind,
              CASE WHEN kind = 'FAILURE_EVIDENCE' THEN format('md5(%L)::uuid', owner) ELSE 'NULL' END,
              CASE WHEN kind = 'REFUSAL' THEN format('md5(%L)::uuid', owner) ELSE 'NULL' END,
              CASE WHEN kind = 'INCIDENT' THEN format('md5(%L)::uuid', owner) ELSE 'NULL' END,
              'documents/qa99d/' || owner || '-' || k || '.jpg')
$$;
-- A carton row of record n.
CREATE FUNCTION pg_temp.carton(n INT, k INT, outcome TEXT, why TEXT) RETURNS TEXT LANGUAGE sql IMMUTABLE AS $$
SELECT format('INSERT INTO fulfillment.shipment_carton_outcome (id, shipment_id, package_id, delivery_record_id, '
              'outcome, refusal_reason, recorded_by, recorded_at) VALUES (md5(%L)::uuid, md5(%L)::uuid, md5(%L)::uuid, '
              'md5(%L)::uuid, %L, %L, md5(''demo:user:editor'')::uuid, NOW())', 'qa99d:c:' || n || ':' || k,
              'qa99d:s:' || n, 'qa99d:p:' || n || ':' || k, 'qa99d:r:' || n, outcome, why)
$$;
-- An incident of trip 1 for shipment n naming carton k.
CREATE FUNCTION pg_temp.incident(n INT, k INT) RETURNS TEXT LANGUAGE sql IMMUTABLE AS $$
SELECT format('INSERT INTO fulfillment.transport_incident (id, load_id, vehicle_id, driver_user_id, shipment_id, type, '
              'cause, recorded_by, recorded_at) VALUES (md5(%L)::uuid, md5(''qa99d:load:1'')::uuid, '
              'md5(''qa99d:v:1'')::uuid, pg_temp.driver(''demo.taixe.hcm.1''), md5(%L)::uuid, ''LOST'', ''rơi dọc '
              'đường'', pg_temp.driver(''demo.taixe.hcm.1''), NOW()); INSERT INTO fulfillment.transport_incident_package '
              '(incident_id, package_id) VALUES (md5(%L)::uuid, md5(%L)::uuid)', 'qa99d:i:' || n || ':' || k,
              'qa99d:s:' || n, 'qa99d:i:' || n || ':' || k, 'qa99d:p:' || n || ':' || k)
$$;

\echo '--- a record (BR-50): once, while HANDED_OVER on a trip that is out, after ARRIVED, a reason of today'
SELECT pg_temp.expect_fail_by('R1 a shipment not handed over (LP-3, on an earlier vehicle)', 'tg_delivery_record_check',
    format('INSERT INTO fulfillment.delivery_record (id, shipment_id, load_id, arrived_milestone_id, result, delivered_on,'
           ' recorded_by, recorded_at) VALUES (gen_random_uuid(), md5(''qa99d:s:6'')::uuid, md5(''qa99d:load:1'')::uuid,'
           ' md5(''qa99d:m:arrived:1'')::uuid, ''DELIVERED'', CURRENT_DATE, pg_temp.driver(''demo.taixe.hcm.1''), NOW())'));
SELECT pg_temp.expect_fail_by('R2 a shipment with no ARRIVED milestone', 'tg_delivery_record_check',
    replace(pg_temp.record(5, 'DELIVERED', NULL, NULL), 'md5(''qa99d:m:arrived:5'')::uuid', 'NULL'));
SELECT pg_temp.expect_fail_by('R3 the ARRIVED milestone of another shipment', 'tg_delivery_record_check',
    replace(pg_temp.record(1, 'DELIVERED', NULL, NULL), 'qa99d:m:arrived:1', 'qa99d:m:arrived:2'));
SELECT pg_temp.expect_fail_by('R4 a reason of before: LOST (GT-1, GT-2)', 'tg_delivery_record_check',
    pg_temp.record(1, 'FAILED', 'LOST', NULL));
SELECT pg_temp.expect_fail_by('R5 a reason of before: DAMAGED', 'tg_delivery_record_check',
    pg_temp.record(1, 'FAILED', 'DAMAGED', NULL));
SELECT pg_temp.expect_fail_by('R6 a reason never known here: LATE', 'tg_delivery_record_check',
    pg_temp.record(1, 'FAILED', 'LATE', NULL));
SELECT pg_temp.expect_fail_by('R7 OTHER without a note', 'ck_delivery_record_other_note',
    pg_temp.record(1, 'FAILED', 'OTHER', NULL));
SELECT pg_temp.expect_fail_by('R8 a failure without a reason', 'ck_delivery_record_failure',
    pg_temp.record(1, 'FAILED', NULL, NULL));
SELECT pg_temp.expect_fail_by('R9 a delivery with a failure reason', 'ck_delivery_record_failure',
    pg_temp.record(1, 'DELIVERED', 'REFUSED', NULL));
SELECT pg_temp.expect_fail_by('R10 entered on behalf without why (GT-16)', 'ck_delivery_record_on_behalf',
    replace(replace(pg_temp.record(1, 'DELIVERED', NULL, NULL), 'recorded_at)', 'recorded_at, entered_on_behalf)'),
            'NOW())', 'NOW(), TRUE)'));
SELECT pg_temp.expect_fail_by('R11 a record on no trip (only the backfill has those)', 'tg_delivery_record_check',
    replace(pg_temp.record(1, 'DELIVERED', NULL, NULL), 'md5(''qa99d:load:1'')::uuid', 'NULL'));
SELECT pg_temp.expect_fail_by('R12 a record on a trip not out (ASSIGNED)', 'tg_delivery_record_check',
    replace(pg_temp.record(1, 'DELIVERED', NULL, NULL), 'qa99d:load:1', 'qa99d:load:2'));
SELECT pg_temp.expect_fail_by('R13 a failure dated as a delivery', 'ck_delivery_record_delivered_on',
    replace(pg_temp.record(1, 'FAILED', 'CUSTOMER_ABSENT', NULL), ', NULL, pg_temp', ', CURRENT_DATE, pg_temp'));

\echo '--- a shipment leaves HANDED_OVER beside its record, of the same result'
SELECT pg_temp.expect_fail_by('S1 failed without its record', 'tg_shipment_outcome_recorded', $q$
    UPDATE fulfillment.shipment SET status = 'DELIVERY_FAILED', failure_reason = 'CUSTOMER_ABSENT', outcome_at = NOW()
     WHERE id = md5('qa99d:s:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('S2 failed with a reason of before (GT-1)', 'tg_shipment_failure_reason_retired', $q$
    UPDATE fulfillment.shipment SET status = 'DELIVERY_FAILED', failure_reason = 'LOST', outcome_at = NOW()
     WHERE id = md5('qa99d:s:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('S3 delivered with exceptions without its day', 'ck_shipment_exceptions_delivered_on', $q$
    UPDATE fulfillment.shipment SET status = 'DELIVERED_WITH_EXCEPTIONS', outcome_at = NOW()
     WHERE id = md5('qa99d:s:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('S4 the record says DELIVERED, the shipment failed', 'tg_shipment_outcome_recorded',
    pg_temp.record(1, 'DELIVERED', NULL, NULL) || '; ' || pg_temp.pod(1, 1) || $q$;
    UPDATE fulfillment.shipment SET status = 'DELIVERY_FAILED', failure_reason = 'CUSTOMER_ABSENT', outcome_at = NOW()
     WHERE id = md5('qa99d:s:1')::uuid $q$);

\echo '--- the record complete at commit (BR-28, BR-46, BR-52, BR-53)'
SELECT pg_temp.expect_fail_by('C1 a delivery without a proof of delivery', 'tg_delivery_record_complete',
    pg_temp.record(1, 'DELIVERED', NULL, NULL));
SELECT pg_temp.expect_fail_by('C2 a delivery with six proofs', 'tg_delivery_record_complete',
    pg_temp.record(1, 'DELIVERED', NULL, NULL) || '; ' || pg_temp.pod(1, 1) || '; ' || pg_temp.pod(1, 2) || '; '
    || pg_temp.pod(1, 3) || '; ' || pg_temp.pod(1, 4) || '; ' || pg_temp.pod(1, 5) || '; ' || pg_temp.pod(1, 6));
SELECT pg_temp.expect_fail_by('C3 a plain delivery with a carton row', 'tg_delivery_record_complete',
    pg_temp.record(1, 'DELIVERED', NULL, NULL) || '; ' || pg_temp.pod(1, 1) || '; '
    || pg_temp.carton(1, 1, 'RECEIVED', NULL));
SELECT pg_temp.expect_fail_by('C4 a failure without a photo', 'tg_delivery_record_complete',
    pg_temp.record(1, 'FAILED', 'CUSTOMER_ABSENT', NULL));
SELECT pg_temp.expect_fail_by('C5 a failure with a proof of delivery', 'tg_delivery_record_complete',
    pg_temp.record(1, 'FAILED', 'CUSTOMER_ABSENT', NULL) || '; ' || pg_temp.photo('FAILURE_EVIDENCE', 'qa99d:r:1', 1)
    || '; ' || pg_temp.pod(1, 1));
SELECT pg_temp.expect_fail_by('C6 an exception missing a carton of the vehicle', 'tg_delivery_record_complete',
    pg_temp.record(1, 'DELIVERED_WITH_EXCEPTIONS', NULL, NULL) || '; ' || pg_temp.pod(1, 1) || '; '
    || pg_temp.carton(1, 1, 'REFUSED', 'WRONG_ITEM') || '; ' || pg_temp.photo('REFUSAL', 'qa99d:c:1:1', 1));
SELECT pg_temp.expect_fail_by('C7 an exception with every carton received', 'tg_delivery_record_complete',
    pg_temp.record(1, 'DELIVERED_WITH_EXCEPTIONS', NULL, NULL) || '; ' || pg_temp.pod(1, 1) || '; '
    || pg_temp.carton(1, 1, 'RECEIVED', NULL) || '; ' || pg_temp.carton(1, 2, 'RECEIVED', NULL));
SELECT pg_temp.expect_fail_by('C8 a refused carton without its photo', 'tg_delivery_record_complete',
    pg_temp.record(1, 'DELIVERED_WITH_EXCEPTIONS', NULL, NULL) || '; ' || pg_temp.pod(1, 1) || '; '
    || pg_temp.carton(1, 1, 'RECEIVED', NULL) || '; ' || pg_temp.carton(1, 2, 'REFUSED', 'WRONG_ITEM'));
SELECT pg_temp.expect_fail_by('C9 a missing carton in no incident', 'tg_delivery_record_complete',
    pg_temp.record(1, 'DELIVERED_WITH_EXCEPTIONS', NULL, NULL) || '; ' || pg_temp.pod(1, 1) || '; '
    || pg_temp.carton(1, 1, 'RECEIVED', NULL) || '; ' || pg_temp.carton(1, 2, 'MISSING', NULL));
SELECT pg_temp.expect_fail_by('C10 a carton refused wet, in no incident', 'tg_delivery_record_complete',
    pg_temp.record(1, 'DELIVERED_WITH_EXCEPTIONS', NULL, NULL) || '; ' || pg_temp.pod(1, 1) || '; '
    || pg_temp.carton(1, 1, 'RECEIVED', NULL) || '; ' || pg_temp.carton(1, 2, 'REFUSED', 'WET') || '; '
    || pg_temp.photo('REFUSAL', 'qa99d:c:1:2', 1));
SELECT pg_temp.expect_fail_by('C11 refused whole with a carton received', 'tg_delivery_record_complete',
    pg_temp.record(1, 'FAILED', 'REFUSED', NULL) || '; ' || pg_temp.photo('FAILURE_EVIDENCE', 'qa99d:r:1', 1) || '; '
    || pg_temp.carton(1, 1, 'RECEIVED', NULL) || '; ' || pg_temp.carton(1, 2, 'REFUSED', 'WRONG_ITEM') || '; '
    || pg_temp.photo('REFUSAL', 'qa99d:c:1:2', 1));
SELECT pg_temp.expect_fail_by('C12 refused whole with no carton row', 'tg_delivery_record_complete',
    pg_temp.record(1, 'FAILED', 'REFUSED', NULL) || '; ' || pg_temp.photo('FAILURE_EVIDENCE', 'qa99d:r:1', 1));

\echo '--- carton rows, photos, incidents on their own'
SELECT pg_temp.expect_fail_by('K1 refused without a criterion', 'ck_shipment_carton_outcome_refusal',
    pg_temp.record(1, 'DELIVERED_WITH_EXCEPTIONS', NULL, NULL) || '; ' || pg_temp.carton(1, 1, 'REFUSED', NULL));
SELECT pg_temp.expect_fail_by('K2 a criterion outside the contract (CUSTOMER_OTHER, GT-15)',
    'ck_shipment_carton_outcome_refusal',
    pg_temp.record(1, 'DELIVERED_WITH_EXCEPTIONS', NULL, NULL) || '; '
    || pg_temp.carton(1, 1, 'REFUSED', 'CUSTOMER_OTHER'));
SELECT pg_temp.expect_fail_by('K3 a carton of another shipment', 'shipment_carton_outcome',
    pg_temp.record(1, 'DELIVERED_WITH_EXCEPTIONS', NULL, NULL) || '; '
    || replace(pg_temp.carton(1, 1, 'RECEIVED', NULL), 'qa99d:p:1:1', 'qa99d:p:2:1'));
SELECT pg_temp.expect_fail_by('K4 a photo of a refusal naming a record', 'ck_delivery_photo_owner',
    pg_temp.record(1, 'FAILED', 'CUSTOMER_ABSENT', NULL) || '; '
    || replace(pg_temp.photo('FAILURE_EVIDENCE', 'qa99d:r:1', 1), '''FAILURE_EVIDENCE''', '''REFUSAL'''));
SELECT pg_temp.expect_fail_by('K5 an incident on a trip that has not left', 'transport_incident: load', $q$
    INSERT INTO fulfillment.transport_incident (id, load_id, vehicle_id, type, cause, recorded_by, recorded_at)
    VALUES (gen_random_uuid(), md5('qa99d:load:2')::uuid, md5('qa99d:v:2')::uuid, 'LOST', 'mất',
            md5('demo:user:editor')::uuid, NOW()) $q$);
SELECT pg_temp.expect_fail_by('K6 an incident naming another vehicle', 'the vehicle and the driver',
    replace(pg_temp.incident(1, 1), 'qa99d:v:1', 'qa99d:v:2'));
SELECT pg_temp.expect_fail_by('K7 an incident naming a carton of another shipment', 'transport_incident_package: carton',
    replace(pg_temp.incident(1, 1), 'md5(''qa99d:p:1:1'')::uuid)', 'md5(''qa99d:p:6:1'')::uuid)'));
SELECT pg_temp.expect_fail_by('K8 an incident without its cause', 'ck_transport_incident_cause',
    replace(pg_temp.incident(1, 1), 'rơi dọc đường', ' '));

\echo '--- happy paths: delivered, delivered with exceptions, refused whole'
SELECT pg_temp.expect_ok('H1 delivered: the record, a proof, the shipment DELIVERED with its day',
    pg_temp.record(1, 'DELIVERED', NULL, NULL) || '; ' || pg_temp.pod(1, 1) || $q$;
    UPDATE fulfillment.shipment SET status = 'DELIVERED', outcome_at = NOW(), outcome_by = md5('demo:user:editor')::uuid,
           delivered_on = CURRENT_DATE
     WHERE id = md5('qa99d:s:1')::uuid $q$);
SELECT pg_temp.expect_ok('H2 with exceptions: one received, one missing in an incident, a proof',
    pg_temp.record(2, 'DELIVERED_WITH_EXCEPTIONS', NULL, NULL) || '; ' || pg_temp.pod(2, 1) || '; '
    || pg_temp.carton(2, 1, 'RECEIVED', NULL) || '; ' || pg_temp.carton(2, 2, 'MISSING', NULL) || '; '
    || pg_temp.incident(2, 2) || '; ' || pg_temp.photo('INCIDENT', 'qa99d:i:2:2', 1) || $q$;
    UPDATE fulfillment.shipment SET status = 'DELIVERED_WITH_EXCEPTIONS', outcome_at = NOW(),
           outcome_by = md5('demo:user:editor')::uuid, delivered_on = CURRENT_DATE
     WHERE id = md5('qa99d:s:2')::uuid $q$);
SELECT pg_temp.expect_ok('H3 refused whole: every carton refused with its photo, one wet in an incident',
    pg_temp.record(3, 'FAILED', 'REFUSED', NULL) || '; ' || pg_temp.photo('FAILURE_EVIDENCE', 'qa99d:r:3', 1) || '; '
    || pg_temp.carton(3, 1, 'REFUSED', 'WRONG_ITEM') || '; ' || pg_temp.photo('REFUSAL', 'qa99d:c:3:1', 1) || '; '
    || pg_temp.carton(3, 2, 'REFUSED', 'WET') || '; ' || pg_temp.photo('REFUSAL', 'qa99d:c:3:2', 1) || '; '
    || pg_temp.incident(3, 2) || $q$;
    UPDATE fulfillment.shipment SET status = 'DELIVERY_FAILED', failure_reason = 'REFUSED', outcome_at = NOW(),
           outcome_by = md5('demo:user:editor')::uuid
     WHERE id = md5('qa99d:s:3')::uuid $q$);
SELECT pg_temp.expect_ok('H4 a standing incident of the trip covers a missing carton recorded later',
    pg_temp.incident(4, 2) || '; ' || pg_temp.record(4, 'DELIVERED_WITH_EXCEPTIONS', NULL, NULL) || '; '
    || pg_temp.pod(4, 1) || '; ' || pg_temp.carton(4, 1, 'RECEIVED', NULL) || '; '
    || pg_temp.carton(4, 2, 'MISSING', NULL) || $q$;
    UPDATE fulfillment.shipment SET status = 'DELIVERED_WITH_EXCEPTIONS', outcome_at = NOW(),
           outcome_by = md5('demo:user:editor')::uuid, delivered_on = CURRENT_DATE
     WHERE id = md5('qa99d:s:4')::uuid $q$);

\echo '--- once, append-only'
SELECT pg_temp.expect_fail_by('O1 a second record of a shipment', 'tg_delivery_record_check',
    replace(pg_temp.record(1, 'DELIVERED', NULL, NULL), 'md5(''qa99d:r:1'')', 'md5(''qa99d:r:1b'')'));
SELECT pg_temp.expect_fail_by('O2 a record rewritten', 'is what was recorded at the delivery point', $q$
    UPDATE fulfillment.delivery_record SET receipt_reservation = 'sửa lại' WHERE id = md5('qa99d:r:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('O3 a record deleted', 'is what was recorded at the delivery point', $q$
    DELETE FROM fulfillment.delivery_record WHERE id = md5('qa99d:r:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('O4 a carton row rewritten', 'changes only once', $q$
    UPDATE fulfillment.shipment_carton_outcome SET outcome = 'RECEIVED' WHERE id = md5('qa99d:c:2:2')::uuid $q$);
SELECT pg_temp.expect_ok('O5 a carton row superseded once (a correction, P6)', $q$
    UPDATE fulfillment.shipment_carton_outcome SET superseded_at = NOW() WHERE id = md5('qa99d:c:2:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('O6 a photo deleted', 'is evidence of a delivery', $q$
    DELETE FROM fulfillment.delivery_photo WHERE incident_id = md5('qa99d:i:2:2')::uuid $q$);
SELECT pg_temp.expect_fail_by('O7 an incident deleted', 'never deleted', $q$
    DELETE FROM fulfillment.transport_incident WHERE id = md5('qa99d:i:2:2')::uuid $q$);
SELECT pg_temp.expect_fail_by('O8 an incident rewritten', 'changes only once', $q$
    UPDATE fulfillment.transport_incident SET type = 'OTHER' WHERE id = md5('qa99d:i:2:2')::uuid $q$);
-- P6 (tg_transport_incident_coverage, BR-53): the missing carton 4:2 stays in a standing incident - another covers it.
SELECT pg_temp.expect_ok('O9 an incident cancelled with a reason, once',
    replace(pg_temp.incident(4, 2), 'qa99d:i:4:2', 'qa99d:i:4:2b') || $q$;
    UPDATE fulfillment.transport_incident SET cancelled_at = NOW(), cancelled_by = md5('demo:user:editor')::uuid,
           cancel_reason = 'ghi nhầm' WHERE id = md5('qa99d:i:4:2')::uuid $q$);

\echo '--- the order keeps the cartons received only when delivered with exceptions'
DO $$
DECLARE
    line ordering.order_shipment_line%ROWTYPE;
BEGIN
    SELECT sl.* INTO line FROM ordering.order_shipment_line sl
      JOIN ordering.order_shipment s ON s.id = sl.shipment_id
     WHERE s.status <> 'DELIVERED_WITH_EXCEPTIONS' ORDER BY sl.shipment_id LIMIT 1;
    IF line.shipment_id IS NULL THEN
        RAISE NOTICE 'skip  L1, L2 (the demo seed has no order shipment)';
        RETURN;
    END IF;
    PERFORM pg_temp.expect_fail_by('L1 cartons received on a shipment not delivered with exceptions',
        'order_shipment_line', format('UPDATE ordering.order_shipment_line SET received_cartons = 1 '
            'WHERE shipment_id = %L AND order_line_id = %L', line.shipment_id, line.order_line_id));
    PERFORM pg_temp.expect_fail_by('L2 an order shipment delivered with exceptions without its cartons received',
        'ck_order_shipment_received', format('UPDATE ordering.order_shipment SET status = '
            '''DELIVERED_WITH_EXCEPTIONS'', outcome_at = NOW() WHERE id = %L', line.shipment_id));
END $$;

ROLLBACK;
