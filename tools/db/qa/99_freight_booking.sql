-- =============================================================================
-- Adversarial checks of the booking side of the shipping budget (HOP-DONG-API §2.3; VC-11, VC-12, VC-13):
--   - a freight overrun review (V20270204000410) asks a price above 0 that needs approval, says why, is decided by
--     someone other than whoever asked, a rejection says why, and at most one waits per load;
--   - a load's booked price (V20270204000420) comes with its source, its time, the budget status and the threshold,
--     VAT only with a carrier's estimate, a budget exactly when the status is not NONE, a review only with a price,
--     and no price while PLANNED; a cancelled booking keeps a price only with its source;
--   - a load plan says which consolidation rule it was created under (V20270204000400, no default);
--   - review fix 2026-12-01 (V20270204000430): a booking with source UNAVAILABLE has no price, no VAT and no approval,
--     and only for a trip that is not checked (NONE or PARTIAL); a PLANNED load holds no booking record at all; a
--     cancelled UNAVAILABLE booking keeps its source without a price.
-- Each rule is attacked by the statement that breaks only it (expect_fail_by names the rule). Needs the demo seed's
-- editor, warehouse HCM and carrier GHN. Rolled back at the end.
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

-- A confirmed plan with one vehicle, its load booked with GHN by hand (as QA 10 builds one).
INSERT INTO fulfillment.load_plan (id, code, request_id, warehouse_id, status, calculated_at, confirmed_at, confirmed_by,
                                   consolidation_allowed)
VALUES (md5('qa99f:plan')::uuid, 'LP-QA-99F', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'CONFIRMED', NOW(), NOW(),
        md5('demo:user:editor')::uuid, FALSE);
INSERT INTO fulfillment.load_plan_vehicle (id, load_plan_id, seq, vehicle_type_id, vehicle_code, vehicle_kind,
                                           inner_length_mm, inner_width_mm, inner_height_mm, max_payload_kg)
SELECT md5('qa99f:veh')::uuid, md5('qa99f:plan')::uuid, 1, t.id, t.code, t.kind, t.inner_length_mm, t.inner_width_mm,
       t.inner_height_mm, t.max_payload_kg
  FROM fulfillment.vehicle_type t WHERE t.code = 'TRUCK-2T5';
INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, status, load_plan_vehicle_id)
VALUES (md5('qa99f:load')::uuid, 'LD-QA-99F', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'PLANNED',
        md5('qa99f:veh')::uuid);

-- One review with every column given, so each attack changes exactly one thing.
CREATE FUNCTION pg_temp.review(status TEXT DEFAULT 'REQUESTED', price NUMERIC DEFAULT 2300000,
                               source TEXT DEFAULT 'DISPATCHER', service TEXT DEFAULT NULL,
                               budget NUMERIC DEFAULT 1760000, budget_status TEXT DEFAULT 'FULL',
                               threshold NUMERIC DEFAULT 10, note TEXT DEFAULT 'Mưa bão',
                               by_user UUID DEFAULT md5('demo:user:editor')::uuid, decided_by UUID DEFAULT NULL,
                               decided BOOLEAN DEFAULT FALSE, decision TEXT DEFAULT NULL,
                               id UUID DEFAULT gen_random_uuid()) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('INSERT INTO fulfillment.freight_overrun_review (id, request_id, load_id, carrier_id, status, '
        || 'price_excl_vat, price_source, service_code, freight_budget, budget_status, threshold_percent, '
        || 'overrun_percent, request_note, requested_by, requested_at, decided_by, decided_at, decision_note) '
        || 'VALUES (%L, gen_random_uuid(), md5(''qa99f:load'')::uuid, md5(''carrier:GHN'')::uuid, %L, %s, %L, %L, %s, '
        || '%L, %s, NULL, %L, %L, NOW(), %L, %s, %L)', id, status, price, source, service, budget, budget_status,
        threshold, note, by_user, decided_by, CASE WHEN decided THEN 'NOW()' ELSE 'NULL' END, decision)
$$;
CREATE TEMP TABLE other_user ON COMMIT DROP AS
SELECT id FROM identity.app_user WHERE id <> md5('demo:user:editor')::uuid ORDER BY id LIMIT 1;

\echo '--- freight_overrun_review'
SELECT pg_temp.expect_ok('R0 a request at 30.68 % over its budget', pg_temp.review(id => md5('qa99f:r0')::uuid));
SELECT pg_temp.expect_fail_by('R1 a second request waiting for the same load', 'uk_freight_overrun_review_pending',
    pg_temp.review());
DELETE FROM fulfillment.freight_overrun_review WHERE id = md5('qa99f:r0')::uuid;
SELECT pg_temp.expect_fail_by('R2 a status outside the list', 'ck_freight_overrun_review_status',
    pg_temp.review(status => 'ESCALATED', decided_by => (SELECT id FROM other_user), decided => TRUE));
SELECT pg_temp.expect_fail_by('R3 a price of 0', 'ck_freight_overrun_review_amounts', pg_temp.review(price => 0));
SELECT pg_temp.expect_fail_by('R4 a price under the threshold: no approval needed', 'ck_freight_overrun_review_needed',
    pg_temp.review(price => 1935999));
SELECT pg_temp.expect_ok('R5 equality at the threshold needs approval', pg_temp.review(price => 1936000,
    id => md5('qa99f:r5')::uuid));
DELETE FROM fulfillment.freight_overrun_review WHERE id = md5('qa99f:r5')::uuid;
SELECT pg_temp.expect_fail_by('R6 APPROVED by whoever asked', 'ck_freight_overrun_review_four_eyes',
    pg_temp.review(status => 'APPROVED', decided_by => md5('demo:user:editor')::uuid, decided => TRUE));
SELECT pg_temp.expect_fail_by('R7 REJECTED by whoever asked', 'ck_freight_overrun_review_four_eyes',
    pg_temp.review(status => 'REJECTED', decided_by => md5('demo:user:editor')::uuid, decided => TRUE,
                   decision => 'quá cao'));
SELECT pg_temp.expect_fail_by('R8 REJECTED without a reason', 'ck_freight_overrun_review_rejected',
    pg_temp.review(status => 'REJECTED', decided_by => (SELECT id FROM other_user), decided => TRUE));
SELECT pg_temp.expect_fail_by('R9 decided fields on a request still waiting', 'ck_freight_overrun_review_decided',
    pg_temp.review(decided_by => (SELECT id FROM other_user), decided => TRUE));
SELECT pg_temp.expect_fail_by('R10 decided without saying when', 'ck_freight_overrun_review_decided',
    pg_temp.review(status => 'APPROVED', decided_by => (SELECT id FROM other_user)));
SELECT pg_temp.expect_fail_by('R11 a typed price naming a service code', 'ck_freight_overrun_review_service',
    pg_temp.review(service => 'TRUCK_1000'));
SELECT pg_temp.expect_fail_by('R12 a carrier''s estimate without its service code', 'ck_freight_overrun_review_service',
    pg_temp.review(source => 'CARRIER_ESTIMATE'));
SELECT pg_temp.expect_fail_by('R13 a trip with no budget is never reviewed', 'ck_freight_overrun_review_budget_status',
    pg_temp.review(budget_status => 'NONE'));
SELECT pg_temp.expect_fail_by('R14 a blank request note', 'ck_freight_overrun_review_note', pg_temp.review(note => '  '));
SELECT pg_temp.expect_fail_by('R15 a blank decision note', 'ck_freight_overrun_review_decision_note',
    pg_temp.review(status => 'APPROVED', decided_by => (SELECT id FROM other_user), decided => TRUE, decision => ' '));
SELECT pg_temp.expect_fail_by('R16 a threshold over 100', 'ck_freight_overrun_review_amounts',
    pg_temp.review(threshold => 100.01));
SELECT pg_temp.expect_ok('R17 approved by someone else, with no note', pg_temp.review(status => 'APPROVED',
    decided_by => (SELECT id FROM other_user), decided => TRUE, id => md5('qa99f:r17')::uuid));

\echo '--- dispatch_load booked price'
SELECT pg_temp.expect_fail_by('L1 a price while PLANNED', 'ck_dispatch_load_price_planned', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = 1900000, booked_price_source = 'DISPATCHER',
           booked_price_at = NOW(), freight_budget = 1760000, freight_budget_status = 'FULL',
           overrun_threshold_percent = 10 WHERE id = md5('qa99f:load')::uuid $q$);
UPDATE fulfillment.dispatch_load SET status = 'VEHICLE_BOOKED', carrier_id = md5('carrier:GHN')::uuid,
       booked_at = NOW(), booked_by = md5('demo:user:editor')::uuid WHERE id = md5('qa99f:load')::uuid;
SELECT pg_temp.expect_fail_by('L2 a price without its source', 'ck_dispatch_load_booked_price', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = 1900000, booked_price_at = NOW(), freight_budget = 1760000,
           freight_budget_status = 'FULL', overrun_threshold_percent = 10 WHERE id = md5('qa99f:load')::uuid $q$);
SELECT pg_temp.expect_fail_by('L3 VAT on a price the dispatcher typed', 'ck_dispatch_load_booked_price', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = 1900000, booked_price_vat = 152000,
           booked_price_source = 'DISPATCHER', booked_price_at = NOW(), freight_budget = 1760000,
           freight_budget_status = 'FULL', overrun_threshold_percent = 10 WHERE id = md5('qa99f:load')::uuid $q$);
SELECT pg_temp.expect_fail_by('L4 budget status NONE with a budget', 'ck_dispatch_load_booked_price', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = 1900000, booked_price_source = 'DISPATCHER',
           booked_price_at = NOW(), freight_budget = 1760000, freight_budget_status = 'NONE',
           overrun_threshold_percent = 10 WHERE id = md5('qa99f:load')::uuid $q$);
SELECT pg_temp.expect_fail_by('L5 status FULL without a budget', 'ck_dispatch_load_booked_price', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = 1900000, booked_price_source = 'DISPATCHER',
           booked_price_at = NOW(), freight_budget_status = 'FULL', overrun_threshold_percent = 10
     WHERE id = md5('qa99f:load')::uuid $q$);
SELECT pg_temp.expect_fail_by('L6 an approval named without a price', 'ck_dispatch_load_booked_price', $q$
    UPDATE fulfillment.dispatch_load SET overrun_review_id = md5('qa99f:r17')::uuid
     WHERE id = md5('qa99f:load')::uuid $q$);
SELECT pg_temp.expect_fail_by('L7 a price without the threshold read', 'ck_dispatch_load_booked_price', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = 1900000, booked_price_source = 'DISPATCHER',
           booked_price_at = NOW(), freight_budget_status = 'NONE' WHERE id = md5('qa99f:load')::uuid $q$);
SELECT pg_temp.expect_fail_by('L8 a source outside the list', 'ck_dispatch_load_booked_price', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = 1900000, booked_price_source = 'QUOTE',
           booked_price_at = NOW(), freight_budget_status = 'NONE', overrun_threshold_percent = 10
     WHERE id = md5('qa99f:load')::uuid $q$);
SELECT pg_temp.expect_ok('L9 an API carrier''s estimate with its VAT and the approval that covered it', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = 2300000, booked_price_vat = 184000,
           booked_price_source = 'CARRIER_ESTIMATE', booked_price_at = NOW(), freight_budget = 1760000,
           freight_budget_status = 'FULL', overrun_threshold_percent = 10, overrun_review_id = md5('qa99f:r17')::uuid
     WHERE id = md5('qa99f:load')::uuid $q$);
SELECT pg_temp.expect_fail_by('L10 back to PLANNED keeping the price', 'ck_dispatch_load_price_planned', $q$
    UPDATE fulfillment.dispatch_load SET status = 'PLANNED', carrier_id = NULL, booked_at = NULL, booked_by = NULL
     WHERE id = md5('qa99f:load')::uuid $q$);

\echo '--- a booking with no price: source UNAVAILABLE (review fix 2026-12-01)'
SELECT pg_temp.expect_fail_by('U1 UNAVAILABLE with a price', 'ck_dispatch_load_booked_price', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = 1900000, booked_price_vat = NULL,
           booked_price_source = 'UNAVAILABLE', booked_price_at = NOW(), freight_budget = NULL,
           freight_budget_status = 'NONE', overrun_threshold_percent = 10, overrun_review_id = NULL
     WHERE id = md5('qa99f:load')::uuid $q$);
SELECT pg_temp.expect_fail_by('U2 UNAVAILABLE on a checked (FULL) trip', 'ck_dispatch_load_booked_price', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = NULL, booked_price_vat = NULL,
           booked_price_source = 'UNAVAILABLE', booked_price_at = NOW(), freight_budget = 1760000,
           freight_budget_status = 'FULL', overrun_threshold_percent = 10, overrun_review_id = NULL
     WHERE id = md5('qa99f:load')::uuid $q$);
SELECT pg_temp.expect_fail_by('U3 UNAVAILABLE with VAT', 'ck_dispatch_load_booked_price', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = NULL, booked_price_vat = 1000,
           booked_price_source = 'UNAVAILABLE', booked_price_at = NOW(), freight_budget = NULL,
           freight_budget_status = 'NONE', overrun_threshold_percent = 10, overrun_review_id = NULL
     WHERE id = md5('qa99f:load')::uuid $q$);
SELECT pg_temp.expect_fail_by('U4 a price missing with a source that is not UNAVAILABLE', 'ck_dispatch_load_booked_price', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = NULL, booked_price_vat = NULL,
           booked_price_source = 'DISPATCHER', booked_price_at = NOW(), freight_budget = NULL,
           freight_budget_status = 'NONE', overrun_threshold_percent = 10, overrun_review_id = NULL
     WHERE id = md5('qa99f:load')::uuid $q$);
SELECT pg_temp.expect_ok('U5 UNAVAILABLE on a PARTIAL trip, its budget kept', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = NULL, booked_price_vat = NULL,
           booked_price_source = 'UNAVAILABLE', booked_price_at = NOW(), freight_budget = 880000,
           freight_budget_status = 'PARTIAL', overrun_threshold_percent = 10, overrun_review_id = NULL
     WHERE id = md5('qa99f:load')::uuid $q$);
SELECT pg_temp.expect_ok('U6 UNAVAILABLE on a trip with no budget', $q$
    UPDATE fulfillment.dispatch_load SET freight_budget = NULL, freight_budget_status = 'NONE'
     WHERE id = md5('qa99f:load')::uuid $q$);
SELECT pg_temp.expect_fail_by('U7 back to PLANNED keeping an UNAVAILABLE booking', 'ck_dispatch_load_price_planned', $q$
    UPDATE fulfillment.dispatch_load SET status = 'PLANNED', carrier_id = NULL, booked_at = NULL, booked_by = NULL
     WHERE id = md5('qa99f:load')::uuid $q$);

\echo '--- load_booking_cancellation price'
SELECT pg_temp.expect_fail_by('C1 a cancelled booking''s price without its source',
    'ck_load_booking_cancellation_price', $q$
    INSERT INTO fulfillment.load_booking_cancellation (id, load_id, carrier_id, cancelled_at, reason, booked_price)
    VALUES (gen_random_uuid(), md5('qa99f:load')::uuid, md5('carrier:GHN')::uuid, NOW(), 'Xe không tới', 1900000) $q$);
SELECT pg_temp.expect_ok('C2 a cancelled booking keeps its price, source and budget', $q$
    INSERT INTO fulfillment.load_booking_cancellation (id, load_id, carrier_id, cancelled_at, reason, booked_price,
                                                       booked_price_source, freight_budget)
    VALUES (gen_random_uuid(), md5('qa99f:load')::uuid, md5('carrier:GHN')::uuid, NOW(), 'Xe không tới', 1900000,
            'DISPATCHER', 1760000) $q$);
SELECT pg_temp.expect_ok('C3 a cancelled booking that had no price keeps its source UNAVAILABLE', $q$
    INSERT INTO fulfillment.load_booking_cancellation (id, load_id, carrier_id, cancelled_at, reason,
                                                       booked_price_source)
    VALUES (gen_random_uuid(), md5('qa99f:load')::uuid, md5('carrier:GHN')::uuid, NOW(), 'Xe không tới',
            'UNAVAILABLE') $q$);
SELECT pg_temp.expect_fail_by('C4 a cancelled UNAVAILABLE booking with a price', 'ck_load_booking_cancellation_price', $q$
    INSERT INTO fulfillment.load_booking_cancellation (id, load_id, carrier_id, cancelled_at, reason, booked_price,
                                                       booked_price_source)
    VALUES (gen_random_uuid(), md5('qa99f:load')::uuid, md5('carrier:GHN')::uuid, NOW(), 'Xe không tới', 1900000,
            'UNAVAILABLE') $q$);
SELECT pg_temp.expect_fail_by('C5 a cancelled booking''s source outside the list', 'ck_load_booking_cancellation_price', $q$
    INSERT INTO fulfillment.load_booking_cancellation (id, load_id, carrier_id, cancelled_at, reason, booked_price,
                                                       booked_price_source)
    VALUES (gen_random_uuid(), md5('qa99f:load')::uuid, md5('carrier:GHN')::uuid, NOW(), 'Xe không tới', 1900000,
            'QUOTE') $q$);

\echo '--- load_plan.consolidation_allowed'
SELECT pg_temp.expect_fail_by('P1 a plan that does not say which rule it was created under', 'consolidation_allowed', $q$
    INSERT INTO fulfillment.load_plan (id, code, request_id, warehouse_id, status, revised_at)
    VALUES (gen_random_uuid(), 'LP-QA-99F2', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'DRAFT', NOW()) $q$);

ROLLBACK;
