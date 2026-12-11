-- =============================================================================
-- Adversarial checks of handing a vehicle over by documents (V20270222000200; owner decisions 04/12/2026, XUAT-PACK-THUTU,
-- XUAT4-TICK, XUAT4-INLAI; kltn-docs 09 §4.2 steps 7-8, BR-18, BR-37). Attacked here:
--   - a print of a vehicle's document pack names a real load and a real user, one of three statuses a pack is printed in,
--     and a SHA-256 in hex (ck_dispatch_load_document_print_status, ck_dispatch_load_document_print_hash,
--     fk_dispatch_load_document_print_by);
--   - its documents are numbered from 1, once each by number and by key, of the four kinds, the key saying the kind
--     (uk_..._seq, uk_..._key, ck_..._kind, ck_..._doc_key, ck_..._ref);
--   - a tick names a document that print holds, once (fk_dispatch_load_document_confirmation_item,
--     uk_dispatch_load_document_confirmation), by a real user;
--   - all three tables are append-only (trg_..._append_only);
--   - ck_dispatch_load_dispatched no longer asks who signed for the carrier: a DISPATCHED load needs who dispatched it, the
--     plate, a shipment and a parcel - and still refuses without any of them.
-- Each rule is attacked by the statement that breaks only it (expect_fail_by names the rule). Needs the demo seed's editor,
-- warehouse HCM and the vehicle type TRUCK-2T5. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
-- The booking of a vehicle is history since V20270329000100 (XR-2): these checks write it on purpose.
SET LOCAL fulfillment.replay_history = 'on';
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

-- A confirmed plan with one vehicle, its load booked with GHN: what a pack is printed for.
INSERT INTO fulfillment.load_plan (id, code, request_id, warehouse_id, status, calculated_at, confirmed_at, confirmed_by,
                                   consolidation_allowed)
VALUES (md5('qa99hd:plan')::uuid, 'LP-QA-HD', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'CONFIRMED', NOW(), NOW(),
        md5('demo:user:editor')::uuid, TRUE);
INSERT INTO fulfillment.load_plan_vehicle (id, load_plan_id, seq, vehicle_type_id, vehicle_code, vehicle_kind,
                                           inner_length_mm, inner_width_mm, inner_height_mm, max_payload_kg)
SELECT md5('qa99hd:veh')::uuid, md5('qa99hd:plan')::uuid, 1, t.id, t.code, t.kind, t.inner_length_mm, t.inner_width_mm,
       t.inner_height_mm, t.max_payload_kg
  FROM fulfillment.vehicle_type t WHERE t.code = 'TRUCK-2T5';
INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, status, load_plan_vehicle_id)
VALUES (md5('qa99hd:load')::uuid, 'LD-QA-HD', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'PLANNED',
        md5('qa99hd:veh')::uuid);
UPDATE fulfillment.dispatch_load
   SET status = 'VEHICLE_BOOKED', booked_at = NOW(),
       booked_by = md5('demo:user:editor')::uuid, vehicle_plate = '51C-123.45', driver_name = 'Tai', waybill_no = 'WB-QA-HD'
 WHERE id = md5('qa99hd:load')::uuid;

\echo '--- the prints of a pack'
SELECT pg_temp.expect_ok('H1 a print of the booked vehicle, by a real user, with its hash', $q$
    INSERT INTO fulfillment.dispatch_load_document_print (id, load_id, printed_at, printed_by, load_status, content_hash)
    VALUES (md5('qa99hd:print')::uuid, md5('qa99hd:load')::uuid, NOW(), md5('demo:user:editor')::uuid, 'VEHICLE_BOOKED',
            repeat('ab', 32)) $q$);
SELECT pg_temp.expect_fail_by('H2 a pack printed for a planned vehicle', 'ck_dispatch_load_document_print_status', $q$
    INSERT INTO fulfillment.dispatch_load_document_print (id, load_id, printed_at, printed_by, load_status, content_hash)
    VALUES (gen_random_uuid(), md5('qa99hd:load')::uuid, NOW(), md5('demo:user:editor')::uuid, 'PLANNED',
            repeat('ab', 32)) $q$);
SELECT pg_temp.expect_fail_by('H3 a hash that is not a SHA-256 in lower-case hex', 'ck_dispatch_load_document_print_hash', $q$
    INSERT INTO fulfillment.dispatch_load_document_print (id, load_id, printed_at, printed_by, load_status, content_hash)
    VALUES (gen_random_uuid(), md5('qa99hd:load')::uuid, NOW(), md5('demo:user:editor')::uuid, 'VEHICLE_BOOKED',
            repeat('AB', 32)) $q$);
SELECT pg_temp.expect_fail_by('H4 a print of a load that does not exist', 'fk_dispatch_load_document_print_load', $q$
    INSERT INTO fulfillment.dispatch_load_document_print (id, load_id, printed_at, printed_by, load_status, content_hash)
    VALUES (gen_random_uuid(), gen_random_uuid(), NOW(), md5('demo:user:editor')::uuid, 'VEHICLE_BOOKED',
            repeat('ab', 32)) $q$);
SELECT pg_temp.expect_fail_by('H5 a print by nobody', 'fk_dispatch_load_document_print_by', $q$
    INSERT INTO fulfillment.dispatch_load_document_print (id, load_id, printed_at, printed_by, load_status, content_hash)
    VALUES (gen_random_uuid(), md5('qa99hd:load')::uuid, NOW(), gen_random_uuid(), 'VEHICLE_BOOKED',
            repeat('ab', 32)) $q$);

\echo '--- its documents'
SELECT pg_temp.expect_ok('H6 the documents of the print: vouchers, manifest, a delivery note, the loading sheet', $q$
    INSERT INTO fulfillment.dispatch_load_document_print_item (id, print_id, seq, doc_key, kind, ref_code) VALUES
        (md5('qa99hd:i1')::uuid, md5('qa99hd:print')::uuid, 1, 'ISSUE_VOUCHER:' || md5('qa99hd:order'), 'ISSUE_VOUCHER',
         'LD-QA-HD/SO-1'),
        (md5('qa99hd:i2')::uuid, md5('qa99hd:print')::uuid, 2, 'MANIFEST', 'MANIFEST', 'LD-QA-HD'),
        (md5('qa99hd:i3')::uuid, md5('qa99hd:print')::uuid, 3, 'DELIVERY_NOTE:' || md5('qa99hd:ship'), 'DELIVERY_NOTE',
         'SO-1-S1'),
        (md5('qa99hd:i4')::uuid, md5('qa99hd:print')::uuid, 4, 'LOADING_SHEET', 'LOADING_SHEET', 'LP-QA-HD #1') $q$);
SELECT pg_temp.expect_fail_by('H7 two documents with one number', 'uk_dispatch_load_document_print_item_seq', $q$
    INSERT INTO fulfillment.dispatch_load_document_print_item (id, print_id, seq, doc_key, kind, ref_code)
    VALUES (gen_random_uuid(), md5('qa99hd:print')::uuid, 2, 'DELIVERY_NOTE:x', 'DELIVERY_NOTE', 'X') $q$);
SELECT pg_temp.expect_fail_by('H8 one document twice', 'uk_dispatch_load_document_print_item_key', $q$
    INSERT INTO fulfillment.dispatch_load_document_print_item (id, print_id, seq, doc_key, kind, ref_code)
    VALUES (gen_random_uuid(), md5('qa99hd:print')::uuid, 9, 'MANIFEST', 'MANIFEST', 'LD-QA-HD') $q$);
SELECT pg_temp.expect_fail_by('H9 a document numbered from zero', 'ck_dispatch_load_document_print_item_seq', $q$
    INSERT INTO fulfillment.dispatch_load_document_print_item (id, print_id, seq, doc_key, kind, ref_code)
    VALUES (gen_random_uuid(), md5('qa99hd:print')::uuid, 0, 'LOADING_SHEET:z', 'LOADING_SHEET', 'X') $q$);
SELECT pg_temp.expect_fail_by('H10 a kind that is not one of the four', 'ck_dispatch_load_document_print_item_kind', $q$
    INSERT INTO fulfillment.dispatch_load_document_print_item (id, print_id, seq, doc_key, kind, ref_code)
    VALUES (gen_random_uuid(), md5('qa99hd:print')::uuid, 10, 'INVOICE', 'INVOICE', 'X') $q$);
SELECT pg_temp.expect_fail_by('H11 a key that does not say its kind', 'ck_dispatch_load_document_print_item_doc_key', $q$
    INSERT INTO fulfillment.dispatch_load_document_print_item (id, print_id, seq, doc_key, kind, ref_code)
    VALUES (gen_random_uuid(), md5('qa99hd:print')::uuid, 11, 'MANIFEST:1', 'DELIVERY_NOTE', 'X') $q$);
SELECT pg_temp.expect_fail_by('H12 a document the screen has no name for', 'ck_dispatch_load_document_print_item_ref', $q$
    INSERT INTO fulfillment.dispatch_load_document_print_item (id, print_id, seq, doc_key, kind, ref_code)
    VALUES (gen_random_uuid(), md5('qa99hd:print')::uuid, 12, 'DELIVERY_NOTE:y', 'DELIVERY_NOTE', '  ') $q$);

\echo '--- the ticks'
SELECT pg_temp.expect_ok('H13 a tick of a document of the print, by a real user', $q$
    INSERT INTO fulfillment.dispatch_load_document_confirmation (id, print_id, doc_key, confirmed_by, confirmed_at)
    VALUES (md5('qa99hd:c1')::uuid, md5('qa99hd:print')::uuid, 'MANIFEST', md5('demo:user:editor')::uuid, NOW()) $q$);
SELECT pg_temp.expect_fail_by('H14 the same document ticked twice', 'uk_dispatch_load_document_confirmation', $q$
    INSERT INTO fulfillment.dispatch_load_document_confirmation (id, print_id, doc_key, confirmed_by, confirmed_at)
    VALUES (gen_random_uuid(), md5('qa99hd:print')::uuid, 'MANIFEST', md5('demo:user:editor')::uuid, NOW()) $q$);
SELECT pg_temp.expect_fail_by('H15 a tick of a document the print does not hold', 'fk_dispatch_load_document_confirmation_item', $q$
    INSERT INTO fulfillment.dispatch_load_document_confirmation (id, print_id, doc_key, confirmed_by, confirmed_at)
    VALUES (gen_random_uuid(), md5('qa99hd:print')::uuid, 'MANIFEST:other', md5('demo:user:editor')::uuid, NOW()) $q$);
SELECT pg_temp.expect_fail_by('H16 a tick by nobody', 'fk_dispatch_load_document_confirmation_by', $q$
    INSERT INTO fulfillment.dispatch_load_document_confirmation (id, print_id, doc_key, confirmed_by, confirmed_at)
    VALUES (gen_random_uuid(), md5('qa99hd:print')::uuid, 'LOADING_SHEET', gen_random_uuid(), NOW()) $q$);

\echo '--- append-only'
SELECT pg_temp.expect_fail_by('H17 a print rewritten', 'dispatch_load_document_print is append-only', $q$
    UPDATE fulfillment.dispatch_load_document_print SET content_hash = repeat('cd', 32)
     WHERE id = md5('qa99hd:print')::uuid $q$);
SELECT pg_temp.expect_fail_by('H18 a document of a print deleted', 'dispatch_load_document_print_item is append-only', $q$
    DELETE FROM fulfillment.dispatch_load_document_print_item WHERE id = md5('qa99hd:i1')::uuid $q$);
SELECT pg_temp.expect_fail_by('H19 a tick rewritten', 'dispatch_load_document_confirmation is append-only', $q$
    UPDATE fulfillment.dispatch_load_document_confirmation SET confirmed_at = NOW() - INTERVAL '1 day'
     WHERE id = md5('qa99hd:c1')::uuid $q$);

\echo '--- DISPATCHED asks no signature, still a plate, a shipment, a parcel and who dispatched it'
CREATE FUNCTION pg_temp.dispatch_sql(extra TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$ UPDATE fulfillment.dispatch_load SET status = 'DISPATCHED', loading_started_at = NOW(),
        loading_started_by = md5('demo:user:editor')::uuid, dispatched_at = NOW(), %s WHERE id = md5('qa99hd:load')::uuid $f$, extra)
$$;
SELECT pg_temp.expect_fail_by('H20 dispatched with no parcel counted', 'ck_dispatch_load_dispatched',
    pg_temp.dispatch_sql($e$dispatched_by = md5('demo:user:editor')::uuid, shipment_count = 1, package_count = 0$e$));
SELECT pg_temp.expect_fail_by('H21 dispatched with no shipment counted', 'ck_dispatch_load_dispatched',
    pg_temp.dispatch_sql($e$dispatched_by = md5('demo:user:editor')::uuid, shipment_count = 0, package_count = 2$e$));
SELECT pg_temp.expect_fail_by('H22 dispatched by nobody', 'ck_dispatch_load_dispatched',
    pg_temp.dispatch_sql($e$shipment_count = 1, package_count = 2$e$));
SELECT pg_temp.expect_fail_by('H23 dispatched with no plate', 'ck_dispatch_load_dispatched',
    pg_temp.dispatch_sql($e$dispatched_by = md5('demo:user:editor')::uuid, shipment_count = 1, package_count = 2,
        vehicle_plate = NULL$e$));
SELECT pg_temp.expect_ok('H24 dispatched with nobody signing for the vehicle',
    pg_temp.dispatch_sql($e$dispatched_by = md5('demo:user:editor')::uuid, shipment_count = 1, package_count = 2$e$));
SELECT pg_temp.expect_ok('H25 a pack copy printed after the handover is a print of a DISPATCHED load', $q$
    INSERT INTO fulfillment.dispatch_load_document_print (id, load_id, printed_at, printed_by, load_status, content_hash)
    VALUES (gen_random_uuid(), md5('qa99hd:load')::uuid, NOW(), md5('demo:user:editor')::uuid, 'DISPATCHED',
            repeat('ef', 32)) $q$);

ROLLBACK;
