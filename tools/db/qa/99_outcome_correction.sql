-- =============================================================================
-- Adversarial checks + happy paths: the warehouse manager corrects a delivery result - whole and carton by carton - and
-- a transport incident (kltn-docs 09 §4.3 step 10, §5.1, BR-28, BR-46, BR-52, BR-53; E17; delivery round P6, owner
-- decisions impl-giao-p6-q1, q2; V20270331000700 ... V20270331000900).
--
-- Each rule is attacked by the statement that breaks only it (expect_fail_by names what fires first - a BEFORE row
-- trigger answers before a CHECK): a correction starts from the shipment's status, of a shipment with a result whose
-- order is not completed (tg_delivery_outcome_correction_check); the directions, the cartons changed, the cartons
-- received, a reason of today (ck_delivery_outcome_correction_*); at commit the shipment is what the correction says,
-- the carton rows in force are its own complete set (every carton once, one received and one refused or missing), a
-- refused carton has its photo, a missing one is in a standing incident, no carton back on a confirmed return receipt
-- is received (tg_delivery_outcome_correction_complete), 1-5 files (tg_delivery_outcome_correction_proof); a carton row
-- of a correction is of its shipment (tg_shipment_carton_outcome_check); an incident keeps covering what it must when
-- it is cancelled or loses a carton (tg_transport_incident_coverage), a cancelled one's cartons stay
-- (tg_transport_incident_package_check); an adjustment of a corrected delivery is one way (ck_einvoice_delivery_corrected,
-- tg_einvoice_line_sign); the order's shipment keeps no cartons received off DELIVERED_WITH_EXCEPTIONS
-- (tg_order_shipment_received_cleared).
-- Needs the demo seed's editor, warehouse HCM, vehicle type TRUCK-2T5, driver demo.taixe.hcm.1 with its profile at HCM,
-- and an order not completed. Rolled back at the end.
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

-- Fixtures, as the application would have left them, written under replica (their own checks are 99_delivery_record):
-- a confirmed plan of HCM, its trip DISPATCHED carrying shipments 1-4 of an order not completed, two cartons each
-- placed on the vehicle. Shipment 1 DELIVERED, 2 DELIVERED_WITH_EXCEPTIONS (carton 1 received, carton 2 missing in
-- incident i2), 3 DELIVERY_FAILED (its carton 1 received back on a confirmed return receipt), 4 RETURNED - each with
-- the driver's record. Shipment 3's cartons are labelled LPN cartons; the others parcels of before.
SET LOCAL session_replication_role = replica;
INSERT INTO fulfillment.load_plan (id, code, request_id, warehouse_id, status, calculated_at, confirmed_at, confirmed_by,
                                   consolidation_allowed)
VALUES (md5('qa99c:plan')::uuid, 'LP-QA-99C', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'CONFIRMED', NOW(), NOW(),
        md5('demo:user:editor')::uuid, TRUE);
INSERT INTO fulfillment.load_plan_vehicle (id, load_plan_id, seq, vehicle_type_id, vehicle_code, vehicle_kind,
                                           inner_length_mm, inner_width_mm, inner_height_mm, max_payload_kg)
SELECT md5('qa99c:pv:1')::uuid, md5('qa99c:plan')::uuid, 1, t.id, t.code, t.kind, t.inner_length_mm,
       t.inner_width_mm, t.inner_height_mm, t.max_payload_kg
  FROM fulfillment.vehicle_type t WHERE t.code = 'TRUCK-2T5';
INSERT INTO fulfillment.vehicle (id, plate, plate_key, vehicle_type_id, warehouse_id, status)
SELECT md5('qa99c:v:1')::uuid, 'QC1-100.01', 'QC110001', t.id, md5('demo:wh:HCM')::uuid, 'AVAILABLE'
  FROM fulfillment.vehicle_type t WHERE t.code = 'TRUCK-2T5';
INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, status, load_plan_vehicle_id, vehicle_id,
                                       driver_user_id, assigned_at, assigned_by, vehicle_plate, driver_name,
                                       loading_started_at, dispatched_at, dispatched_by, shipment_count, package_count)
VALUES (md5('qa99c:load:1')::uuid, 'SFC-QA-C-1', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'DISPATCHED',
        md5('qa99c:pv:1')::uuid, md5('qa99c:v:1')::uuid, pg_temp.driver('demo.taixe.hcm.1'), NOW() - INTERVAL '3 hours',
        md5('demo:user:editor')::uuid, 'QC1-100.01', 'Tai', NOW() - INTERVAL '2 hours', NOW() - INTERVAL '2 hours',
        md5('demo:user:editor')::uuid, 4, 8);
INSERT INTO fulfillment.shipment (id, order_id, status, code, warehouse_id, ready_at, handed_over_at, handed_over_by,
                                  load_id, package_count, failure_reason, outcome_at, outcome_by, delivered_on,
                                  created_at)
SELECT md5('qa99c:s:' || n)::uuid,
       (SELECT o.id FROM ordering.customer_order o
         WHERE o.status NOT IN ('COMPLETED', 'CLOSED', 'CANCELLED') AND o.completed_at IS NULL ORDER BY o.id LIMIT 1),
       (ARRAY['DELIVERED', 'DELIVERED_WITH_EXCEPTIONS', 'DELIVERY_FAILED', 'RETURNED'])[n], 'SO-QA-99C-S' || n,
       md5('demo:wh:HCM')::uuid, NOW() - INTERVAL '1 day', NOW() - INTERVAL '2 hours', md5('demo:user:editor')::uuid,
       md5('qa99c:load:1')::uuid, 2, CASE WHEN n IN (3, 4) THEN 'CUSTOMER_ABSENT' END, NOW() - INTERVAL '1 hour',
       pg_temp.driver('demo.taixe.hcm.1'), CASE WHEN n IN (1, 2) THEN CURRENT_DATE END, NOW() - INTERVAL '1 day'
  FROM generate_series(1, 4) AS n;
INSERT INTO fulfillment.dispatch_load_shipment (id, load_id, shipment_id, active, added_at, added_by)
SELECT gen_random_uuid(), md5('qa99c:load:1')::uuid, md5('qa99c:s:' || n)::uuid, TRUE, NOW() - INTERVAL '1 day',
       md5('demo:user:editor')::uuid
  FROM generate_series(1, 4) AS n;
INSERT INTO fulfillment.package (id, pack_id, package_no, label_code, status, sealed_at, sealed_by, weight_kg,
                                 length_cm, width_cm, height_cm, shipment_id, created_at)
SELECT md5('qa99c:p:' || n || ':' || k)::uuid, md5('qa99c:pack:' || n)::uuid, k, 'PKG-QA-99C-' || n || '-' || k,
       'SEALED', NOW() - INTERVAL '1 day', md5('demo:user:editor')::uuid, 8, 60, 40, 50, md5('qa99c:s:' || n)::uuid,
       NOW() - INTERVAL '1 day'
  FROM generate_series(1, 4) AS n CROSS JOIN generate_series(1, 2) AS k WHERE n <> 3;
INSERT INTO fulfillment.package (id, pack_id, package_no, label_code, status, weight_kg, length_cm, width_cm, height_cm,
                                 dim_weight_kg, shipment_id, pick_line_id, lpn, checked_at, checked_by, labeled_at,
                                 labeled_by, label_version, created_at)
SELECT md5('qa99c:p:3:' || k)::uuid, md5('qa99c:pack:3')::uuid, k, 'PKG-QA-99C-3-' || k, 'LABELED', 8, 60, 40, 50,
       24, md5('qa99c:s:3')::uuid, md5('qa99c:pl:' || k)::uuid, 'LPN-QA99C-' || k, NOW() - INTERVAL '1 day',
       md5('demo:user:editor')::uuid, NOW() - INTERVAL '1 day', md5('demo:user:editor')::uuid, 1,
       NOW() - INTERVAL '1 day'
  FROM generate_series(1, 2) AS k;
INSERT INTO fulfillment.load_placement (id, load_plan_id, load_plan_vehicle_id, package_id, x_mm, y_mm, z_mm, w_mm,
                                        h_mm, d_mm, orientation)
SELECT gen_random_uuid(), md5('qa99c:plan')::uuid, md5('qa99c:pv:1')::uuid, md5('qa99c:p:' || n || ':' || k)::uuid,
       (n * 2 + k) * 700, 0, 0, 600, 500, 400, 0
  FROM generate_series(1, 4) AS n CROSS JOIN generate_series(1, 2) AS k;
INSERT INTO fulfillment.delivery_record (id, shipment_id, load_id, result, failure_reason, delivered_on, recorded_by,
                                         recorded_at)
SELECT md5('qa99c:r:' || n)::uuid, md5('qa99c:s:' || n)::uuid, md5('qa99c:load:1')::uuid,
       (ARRAY['DELIVERED', 'DELIVERED_WITH_EXCEPTIONS', 'FAILED', 'FAILED'])[n],
       CASE WHEN n IN (3, 4) THEN 'CUSTOMER_ABSENT' END, CASE WHEN n IN (1, 2) THEN CURRENT_DATE END,
       pg_temp.driver('demo.taixe.hcm.1'), NOW() - INTERVAL '1 hour'
  FROM generate_series(1, 4) AS n;
INSERT INTO fulfillment.shipment_pod_file (id, shipment_id, storage_key, file_name, content_type, size_bytes,
                                           uploaded_by, uploaded_at, delivery_record_id)
SELECT gen_random_uuid(), md5('qa99c:s:' || n)::uuid, 'documents/qa99c/pod-' || n || '.jpg', 'bien-ban.jpg',
       'image/jpeg', 100, md5('demo:user:editor')::uuid, NOW(), md5('qa99c:r:' || n)::uuid
  FROM generate_series(1, 2) AS n;
INSERT INTO fulfillment.shipment_carton_outcome (id, shipment_id, package_id, delivery_record_id, outcome, recorded_by,
                                                 recorded_at)
VALUES (md5('qa99c:c:2:1')::uuid, md5('qa99c:s:2')::uuid, md5('qa99c:p:2:1')::uuid, md5('qa99c:r:2')::uuid,
        'RECEIVED', md5('demo:user:editor')::uuid, NOW() - INTERVAL '1 hour'),
       (md5('qa99c:c:2:2')::uuid, md5('qa99c:s:2')::uuid, md5('qa99c:p:2:2')::uuid, md5('qa99c:r:2')::uuid,
        'MISSING', md5('demo:user:editor')::uuid, NOW() - INTERVAL '1 hour');
INSERT INTO fulfillment.transport_incident (id, load_id, vehicle_id, driver_user_id, shipment_id, type, cause,
                                            recorded_by, recorded_at)
VALUES (md5('qa99c:i2')::uuid, md5('qa99c:load:1')::uuid, md5('qa99c:v:1')::uuid, pg_temp.driver('demo.taixe.hcm.1'),
        md5('qa99c:s:2')::uuid, 'LOST', 'rơi dọc đường', pg_temp.driver('demo.taixe.hcm.1'), NOW() - INTERVAL '1 hour');
INSERT INTO fulfillment.transport_incident_package (incident_id, package_id)
VALUES (md5('qa99c:i2')::uuid, md5('qa99c:p:2:2')::uuid);
SET LOCAL session_replication_role = origin;

-- Shipment 3's carton 1 received back on a confirmed return receipt (q2 of P6). Skipped where the receipt tables have
-- grown a rule this fixture does not satisfy - the check that needs it says so.
DO $$
BEGIN
    SET LOCAL session_replication_role = replica;
    INSERT INTO procurement.goods_receipts (id, receipt_number, warehouse_id, status, received_at, received_by,
                                            receipt_type, customer_order_id, return_shipment_id, confirmed_at,
                                            confirmed_by, closed_at)
    SELECT md5('qa99c:gr')::uuid, 'GR-QA-99C', md5('demo:wh:HCM')::uuid, 'CLOSED', NOW(), md5('demo:user:editor')::uuid,
           'RETURN', s.order_id, s.id, NOW(), md5('demo:user:editor')::uuid, NOW()
      FROM fulfillment.shipment s WHERE s.id = md5('qa99c:s:3')::uuid;
    INSERT INTO procurement.goods_receipt_return_cartons (id, receipt_id, stock_package_id, lpn, sku, quantity,
                                                          counted_qty, stock_entered, counted_by, scanned_by)
    VALUES (gen_random_uuid(), md5('qa99c:gr')::uuid, gen_random_uuid(), 'LPN-QA99C-1', 'QA-SKU', 1, 1, TRUE,
            md5('demo:user:editor')::uuid, md5('demo:user:editor')::uuid);
    SET LOCAL session_replication_role = origin;
EXCEPTION WHEN OTHERS THEN
    RAISE NOTICE 'skip  the return receipt fixture: %', SQLERRM;
END $$;
SET LOCAL session_replication_role = origin;

-- A correction of shipment n (id qa99c:k:<n><tag>), as OutcomeCorrections writes it first.
CREATE FUNCTION pg_temp.correction(n INT, tag TEXT, from_status TEXT, to_status TEXT, reason TEXT, changed BOOLEAN,
                                   before_count INT, after_count INT) RETURNS TEXT LANGUAGE sql IMMUTABLE AS $$
SELECT format('INSERT INTO fulfillment.delivery_outcome_correction (id, shipment_id, from_status, to_status, '
              'failure_reason, reason, corrected_by, corrected_at, undone_delivered_at, carton_outcomes_changed, '
              'received_before, received_after) VALUES (md5(%L)::uuid, md5(%L)::uuid, %L, %L, %L, ''biên bản ghi sai'', '
              'md5(''demo:user:editor'')::uuid, NOW(), %s, %L, %s, %s)', 'qa99c:k:' || n || tag, 'qa99c:s:' || n,
              from_status, to_status, reason,
              CASE WHEN to_status = 'DELIVERY_FAILED' AND from_status <> 'DELIVERY_FAILED'
                   THEN 'NOW() - INTERVAL ''1 hour''' ELSE 'NULL' END, changed, before_count, after_count)
$$;
-- Its proof of delivery, or its own file.
CREATE FUNCTION pg_temp.cpod(n INT, tag TEXT) RETURNS TEXT LANGUAGE sql IMMUTABLE AS $$
SELECT format('INSERT INTO fulfillment.shipment_pod_file (id, shipment_id, storage_key, file_name, content_type, '
              'size_bytes, uploaded_by, uploaded_at, correction_id) VALUES (gen_random_uuid(), md5(%L)::uuid, %L, '
              '''sua.jpg'', ''image/jpeg'', 100, md5(''demo:user:editor'')::uuid, NOW(), md5(%L)::uuid)',
              'qa99c:s:' || n, 'documents/qa99c/k-' || n || tag || '.jpg', 'qa99c:k:' || n || tag)
$$;
CREATE FUNCTION pg_temp.cfile(n INT, tag TEXT) RETURNS TEXT LANGUAGE sql IMMUTABLE AS $$
SELECT format('INSERT INTO fulfillment.delivery_outcome_correction_file (id, correction_id, storage_key, file_name, '
              'content_type, size_bytes, uploaded_by, uploaded_at) VALUES (gen_random_uuid(), md5(%L)::uuid, %L, '
              '''sua.jpg'', ''image/jpeg'', 100, md5(''demo:user:editor'')::uuid, NOW())', 'qa99c:k:' || n || tag,
              'documents/qa99c/f-' || n || tag || '.jpg')
$$;
-- A carton row of the correction, and a photo of it.
CREATE FUNCTION pg_temp.ccarton(n INT, tag TEXT, k INT, outcome TEXT, why TEXT) RETURNS TEXT LANGUAGE sql IMMUTABLE AS $$
SELECT format('INSERT INTO fulfillment.shipment_carton_outcome (id, shipment_id, package_id, correction_id, outcome, '
              'refusal_reason, recorded_by, recorded_at) VALUES (md5(%L)::uuid, md5(%L)::uuid, md5(%L)::uuid, '
              'md5(%L)::uuid, %L, %L, md5(''demo:user:editor'')::uuid, NOW())', 'qa99c:cc:' || n || tag || ':' || k,
              'qa99c:s:' || n, 'qa99c:p:' || n || ':' || k, 'qa99c:k:' || n || tag, outcome, why)
$$;
CREATE FUNCTION pg_temp.cphoto(n INT, tag TEXT, k INT) RETURNS TEXT LANGUAGE sql IMMUTABLE AS $$
SELECT format('INSERT INTO fulfillment.delivery_photo (id, kind, carton_outcome_id, storage_key, file_name, '
              'content_type, size_bytes, uploaded_by, uploaded_at) VALUES (gen_random_uuid(), ''REFUSAL'', '
              'md5(%L)::uuid, %L, ''anh.jpg'', ''image/jpeg'', 100, md5(''demo:user:editor'')::uuid, NOW())',
              'qa99c:cc:' || n || tag || ':' || k, 'documents/qa99c/ph-' || n || tag || '-' || k || '.jpg')
$$;
-- The shipment moved to the correction's result.
CREATE FUNCTION pg_temp.moved(n INT, status TEXT) RETURNS TEXT LANGUAGE sql IMMUTABLE AS $$
SELECT format('UPDATE fulfillment.shipment SET status = %L, failure_reason = %s, delivered_on = %s, outcome_at = NOW() '
              'WHERE id = md5(%L)::uuid', status,
              CASE WHEN status = 'DELIVERY_FAILED' THEN '''CUSTOMER_ABSENT''' ELSE 'NULL' END,
              CASE WHEN status = 'DELIVERY_FAILED' THEN 'NULL' ELSE 'CURRENT_DATE' END, 'qa99c:s:' || n)
$$;
-- The carton rows of shipment n in force superseded.
CREATE FUNCTION pg_temp.superseded(n INT) RETURNS TEXT LANGUAGE sql IMMUTABLE AS $$
SELECT format('UPDATE fulfillment.shipment_carton_outcome SET superseded_at = NOW() WHERE shipment_id = md5(%L)::uuid '
              'AND superseded_at IS NULL', 'qa99c:s:' || n)
$$;

\echo '--- a correction: of a result, from the status the shipment has, while the order is not completed (E17, q2)'
SELECT pg_temp.expect_fail_by('A1 a correction of a RETURNED shipment', 'tg_delivery_outcome_correction_check',
    pg_temp.correction(4, 'a', 'DELIVERY_FAILED', 'DELIVERED', NULL, FALSE, 0, 2));
SELECT pg_temp.expect_fail_by('A2 a correction from a status the shipment does not have',
    'tg_delivery_outcome_correction_check', pg_temp.correction(1, 'a', 'DELIVERY_FAILED', 'DELIVERED', NULL, FALSE, 0, 2));
-- The fixture order marked completed (completed_at, as a claim reopening it would leave it) inside the statement only.
SELECT pg_temp.expect_fail_by('A3 a correction of a delivery of an order completed (E17, q2)',
    'tg_delivery_outcome_correction_check', $q$
    SET LOCAL session_replication_role = replica;
    UPDATE ordering.customer_order SET completed_at = NOW()
     WHERE id = (SELECT order_id FROM fulfillment.shipment WHERE id = md5('qa99c:s:1')::uuid);
    SET LOCAL session_replication_role = origin; $q$
    || pg_temp.correction(1, 'a', 'DELIVERED', 'DELIVERY_FAILED', 'CUSTOMER_ABSENT', FALSE, 2, 0));
SELECT pg_temp.expect_fail_by('A4 a delivery corrected to itself', 'ck_delivery_outcome_correction_statuses',
    pg_temp.correction(1, 'a', 'DELIVERED', 'DELIVERED', NULL, FALSE, 2, 2));
SELECT pg_temp.expect_fail_by('A5 a failure that still received a carton', 'ck_delivery_outcome_correction_received',
    pg_temp.correction(1, 'a', 'DELIVERED', 'DELIVERY_FAILED', 'CUSTOMER_ABSENT', FALSE, 2, 1));
SELECT pg_temp.expect_fail_by('A6 a new failure for a reason of before (GT-1)',
    'ck_delivery_outcome_correction_reason_current',
    pg_temp.correction(1, 'a', 'DELIVERED', 'DELIVERY_FAILED', 'LOST', FALSE, 2, 0));
SELECT pg_temp.expect_fail_by('A7 a delivery with exceptions whose cartons did not change',
    'ck_delivery_outcome_correction_cartons',
    pg_temp.correction(1, 'a', 'DELIVERED', 'DELIVERED_WITH_EXCEPTIONS', NULL, FALSE, 2, 1));

\echo '--- complete at commit: the result, its cartons, its files (BR-28, BR-46, BR-52, BR-53; q2)'
SELECT pg_temp.expect_fail_by('C1 a correction without a file', 'has no evidence',
    pg_temp.correction(1, 'b', 'DELIVERED', 'DELIVERY_FAILED', 'CUSTOMER_ABSENT', FALSE, 2, 0) || '; '
    || pg_temp.moved(1, 'DELIVERY_FAILED'));
SELECT pg_temp.expect_fail_by('C2 the shipment left as it was', 'tg_delivery_outcome_correction_complete',
    pg_temp.correction(1, 'b', 'DELIVERED', 'DELIVERY_FAILED', 'CUSTOMER_ABSENT', FALSE, 2, 0) || '; '
    || pg_temp.cfile(1, 'b'));
SELECT pg_temp.expect_fail_by('C3 a new set that misses a carton of the vehicle', 'every carton once',
    pg_temp.correction(1, 'b', 'DELIVERED', 'DELIVERED_WITH_EXCEPTIONS', NULL, TRUE, 2, 1) || '; '
    || pg_temp.cpod(1, 'b') || '; ' || pg_temp.ccarton(1, 'b', 1, 'RECEIVED', NULL) || '; '
    || pg_temp.moved(1, 'DELIVERED_WITH_EXCEPTIONS'));
SELECT pg_temp.expect_fail_by('C4 a delivery with exceptions with every carton received', 'at least one of each',
    pg_temp.correction(1, 'b', 'DELIVERED', 'DELIVERED_WITH_EXCEPTIONS', NULL, TRUE, 2, 2) || '; '
    || pg_temp.cpod(1, 'b') || '; ' || pg_temp.ccarton(1, 'b', 1, 'RECEIVED', NULL) || '; '
    || pg_temp.ccarton(1, 'b', 2, 'RECEIVED', NULL) || '; ' || pg_temp.moved(1, 'DELIVERED_WITH_EXCEPTIONS'));
SELECT pg_temp.expect_fail_by('C5 a missing carton in no incident (BR-53)', 'in no transport',
    pg_temp.correction(1, 'b', 'DELIVERED', 'DELIVERED_WITH_EXCEPTIONS', NULL, TRUE, 2, 1) || '; '
    || pg_temp.cpod(1, 'b') || '; ' || pg_temp.ccarton(1, 'b', 1, 'RECEIVED', NULL) || '; '
    || pg_temp.ccarton(1, 'b', 2, 'MISSING', NULL) || '; ' || pg_temp.moved(1, 'DELIVERED_WITH_EXCEPTIONS'));
SELECT pg_temp.expect_fail_by('C6 a refused carton without its photo (BR-52)', 'without a photo',
    pg_temp.correction(1, 'b', 'DELIVERED', 'DELIVERED_WITH_EXCEPTIONS', NULL, TRUE, 2, 1) || '; '
    || pg_temp.cpod(1, 'b') || '; ' || pg_temp.ccarton(1, 'b', 1, 'RECEIVED', NULL) || '; '
    || pg_temp.ccarton(1, 'b', 2, 'REFUSED', 'WRONG_ITEM') || '; ' || pg_temp.moved(1, 'DELIVERED_WITH_EXCEPTIONS'));
SELECT pg_temp.expect_fail_by('C7 a new set beside the rows in force (not superseded)',
    'uk_shipment_carton_outcome_current',
    pg_temp.correction(2, 'b', 'DELIVERED_WITH_EXCEPTIONS', 'DELIVERED_WITH_EXCEPTIONS', NULL, TRUE, 1, 1) || '; '
    || pg_temp.cpod(2, 'b') || '; ' || pg_temp.ccarton(2, 'b', 1, 'RECEIVED', NULL));
SELECT pg_temp.expect_fail_by('C8 corrected to a delivery, the rows of the exceptions left in force',
    'tg_delivery_outcome_correction_complete',
    pg_temp.correction(2, 'b', 'DELIVERED_WITH_EXCEPTIONS', 'DELIVERED', NULL, TRUE, 1, 2) || '; '
    || pg_temp.cpod(2, 'b') || '; ' || pg_temp.moved(2, 'DELIVERED'));
SELECT pg_temp.expect_fail_by('C9 a carton row of a correction of another shipment', 'is not of shipment',
    pg_temp.correction(2, 'b', 'DELIVERED_WITH_EXCEPTIONS', 'DELIVERED', NULL, TRUE, 1, 2) || '; '
    || replace(pg_temp.ccarton(1, 'x', 1, 'RECEIVED', NULL), 'qa99c:k:1x', 'qa99c:k:2b'));
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM procurement.goods_receipts WHERE id = md5('qa99c:gr')::uuid) THEN
        RAISE NOTICE 'skip  C10 (no return receipt fixture)';
        RETURN;
    END IF;
    PERFORM pg_temp.expect_fail_by('C10 a carton back on a confirmed return receipt corrected to received (q2)',
        'confirmed return receipt',
        pg_temp.correction(3, 'b', 'DELIVERY_FAILED', 'DELIVERED', NULL, FALSE, 0, 2) || '; '
        || pg_temp.cpod(3, 'b') || '; ' || pg_temp.moved(3, 'DELIVERED'));
END $$;

\echo '--- transport incidents: cancelled or a carton taken off, never leaving a missing carton uncovered (BR-53)'
SELECT pg_temp.expect_fail_by('I1 the incident of a missing carton cancelled', 'tg_transport_incident_coverage', $q$
    UPDATE fulfillment.transport_incident SET cancelled_at = NOW(), cancelled_by = md5('demo:user:editor')::uuid,
           cancel_reason = 'ghi nhầm' WHERE id = md5('qa99c:i2')::uuid $q$);
SELECT pg_temp.expect_fail_by('I2 the missing carton taken off its incident', 'tg_transport_incident_coverage', $q$
    INSERT INTO fulfillment.transport_incident_package (incident_id, package_id)
    VALUES (md5('qa99c:i2')::uuid, md5('qa99c:p:2:1')::uuid);
    DELETE FROM fulfillment.transport_incident_package
     WHERE incident_id = md5('qa99c:i2')::uuid AND package_id = md5('qa99c:p:2:2')::uuid $q$);
SELECT pg_temp.expect_fail_by('I3 an incident left with no carton', 'keeps at least one carton', $q$
    INSERT INTO fulfillment.transport_incident (id, load_id, vehicle_id, driver_user_id, shipment_id, type, cause,
                                                recorded_by, recorded_at)
    VALUES (md5('qa99c:i9')::uuid, md5('qa99c:load:1')::uuid, md5('qa99c:v:1')::uuid,
            pg_temp.driver('demo.taixe.hcm.1'), md5('qa99c:s:2')::uuid, 'LOST', 'mất', md5('demo:user:editor')::uuid,
            NOW());
    INSERT INTO fulfillment.transport_incident_package (incident_id, package_id)
    VALUES (md5('qa99c:i9')::uuid, md5('qa99c:p:2:2')::uuid);
    DELETE FROM fulfillment.transport_incident_package WHERE incident_id = md5('qa99c:i9')::uuid $q$);
SELECT pg_temp.expect_fail_by('I4 a carton of an incident changed in place', 'never changed', $q$
    UPDATE fulfillment.transport_incident_package SET package_id = md5('qa99c:p:2:1')::uuid
     WHERE incident_id = md5('qa99c:i2')::uuid $q$);
SELECT pg_temp.expect_ok('I5 the list replaced: another standing incident covers the missing carton', $q$
    INSERT INTO fulfillment.transport_incident (id, load_id, vehicle_id, driver_user_id, shipment_id, type, cause,
                                                recorded_by, recorded_at, entered_by_manager)
    VALUES (md5('qa99c:i3')::uuid, md5('qa99c:load:1')::uuid, md5('qa99c:v:1')::uuid,
            pg_temp.driver('demo.taixe.hcm.1'), md5('qa99c:s:2')::uuid, 'LOST', 'mất trên xe',
            md5('demo:user:editor')::uuid, NOW(), TRUE);
    INSERT INTO fulfillment.transport_incident_package (incident_id, package_id)
    VALUES (md5('qa99c:i3')::uuid, md5('qa99c:p:2:2')::uuid);
    UPDATE fulfillment.transport_incident SET cancelled_at = NOW(), cancelled_by = md5('demo:user:editor')::uuid,
           cancel_reason = 'trùng sự cố' WHERE id = md5('qa99c:i2')::uuid $q$);
SELECT pg_temp.expect_fail_by('I6 a carton added to a cancelled incident', 'is cancelled', $q$
    INSERT INTO fulfillment.transport_incident_package (incident_id, package_id)
    VALUES (md5('qa99c:i2')::uuid, md5('qa99c:p:2:1')::uuid) $q$);

\echo '--- happy paths: every direction, carton by carton; the driver''s record untouched'
SELECT pg_temp.expect_ok('H1 DELIVERED → DELIVERED_WITH_EXCEPTIONS: one received, one refused with its photo',
    pg_temp.correction(1, 'h', 'DELIVERED', 'DELIVERED_WITH_EXCEPTIONS', NULL, TRUE, 2, 1) || '; '
    || pg_temp.cpod(1, 'h') || '; ' || pg_temp.ccarton(1, 'h', 1, 'RECEIVED', NULL) || '; '
    || pg_temp.ccarton(1, 'h', 2, 'REFUSED', 'WRONG_ITEM') || '; ' || pg_temp.cphoto(1, 'h', 2) || '; '
    || pg_temp.moved(1, 'DELIVERED_WITH_EXCEPTIONS'));
SELECT pg_temp.expect_ok('H2 DELIVERED_WITH_EXCEPTIONS → DELIVERED: the rows superseded, a proof of delivery',
    pg_temp.superseded(2) || '; ' || pg_temp.correction(2, 'h', 'DELIVERED_WITH_EXCEPTIONS', 'DELIVERED', NULL, TRUE,
    1, 2) || '; ' || pg_temp.cpod(2, 'h') || '; ' || pg_temp.moved(2, 'DELIVERED'));
SELECT pg_temp.expect_ok('H3 DELIVERED_WITH_EXCEPTIONS → its cartons corrected: both received but one wrong item',
    pg_temp.superseded(1) || '; ' || pg_temp.correction(1, 'i', 'DELIVERED_WITH_EXCEPTIONS',
    'DELIVERED_WITH_EXCEPTIONS', NULL, TRUE, 1, 1) || '; ' || pg_temp.cpod(1, 'i') || '; '
    || pg_temp.ccarton(1, 'i', 1, 'REFUSED', 'WRONG_ITEM') || '; ' || pg_temp.cphoto(1, 'i', 1) || '; '
    || pg_temp.ccarton(1, 'i', 2, 'RECEIVED', NULL));
SELECT pg_temp.expect_ok('H3b its cartons corrected again: the carton refused before keeps its photo',
    pg_temp.superseded(1) || '; ' || pg_temp.correction(1, 'j', 'DELIVERED_WITH_EXCEPTIONS',
    'DELIVERED_WITH_EXCEPTIONS', NULL, TRUE, 1, 1) || '; ' || pg_temp.cpod(1, 'j') || '; '
    || pg_temp.ccarton(1, 'j', 1, 'REFUSED', 'WRONG_ITEM') || '; ' || pg_temp.ccarton(1, 'j', 2, 'RECEIVED', NULL));
SELECT pg_temp.expect_ok('H4 DELIVERED → DELIVERY_FAILED: the files kept with the correction',
    pg_temp.correction(2, 'i', 'DELIVERED', 'DELIVERY_FAILED', 'CUSTOMER_ABSENT', FALSE, 2, 0) || '; '
    || pg_temp.cfile(2, 'i') || '; ' || pg_temp.moved(2, 'DELIVERY_FAILED'));
DO $$
BEGIN
    IF (SELECT count(*) FROM fulfillment.delivery_record WHERE id IN (md5('qa99c:r:1')::uuid, md5('qa99c:r:2')::uuid)
          AND result IN ('DELIVERED', 'DELIVERED_WITH_EXCEPTIONS')) <> 2 THEN
        RAISE EXCEPTION 'FAIL  H5 the driver''s records changed';
    END IF;
    RAISE NOTICE 'ok    H5 the driver''s records as they were (BR-50)';
END $$;

ROLLBACK;
