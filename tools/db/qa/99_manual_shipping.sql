-- =============================================================================
-- Adversarial checks of shipping declared by hand (owner decision 2026-12-02; V20270206000100 - V20270206000500; kltn-docs
-- 09 §4.5): the warehouse books a vehicle outside the system and types the carrier, the agreed price (excluding VAT),
-- plate, driver and waybill number; the warehouse manager records the journey milestones. Attacked here:
--   - the load's booked price comes with the time it was recorded and never below zero, and a PLANNED load has none
--     (ck_dispatch_load_booked_price, ck_dispatch_load_price_planned); a cancelled booking keeps a price not below zero
--     (ck_load_booking_cancellation_price);
--   - a journey milestone is PICKED_UP or IN_TRANSIT, once per load, typed by a real user (or by nobody, on a row the
--     webhook wrote before), and never rewritten nor deleted (ck_tracking_milestone_kind, uk_tracking_milestone,
--     fk_tracking_milestone_recorded_by, trg_tracking_milestone_append_only);
--   - everything of the carrier integration is gone: its tables and function, the dropped columns (carrier connection,
--     booked price source / VAT / budget / overrun, milestone source, carrier event ids, geo points, fee suggestion,
--     budget per carton), the permissions of the removed features and the notifications of their categories; and the
--     manual milestone permission is held by the warehouse manager and the administrator alone.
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

-- Fixtures: a confirmed plan with one vehicle and its load, still PLANNED; a second load, cancelled (it needs no plan),
-- that holds no milestone yet.
INSERT INTO fulfillment.load_plan (id, code, request_id, warehouse_id, status, calculated_at, confirmed_at, confirmed_by,
                                   consolidation_allowed)
VALUES (md5('qa99m:plan')::uuid, 'LP-QA-99M', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'CONFIRMED', NOW(), NOW(),
        md5('demo:user:editor')::uuid, FALSE);
INSERT INTO fulfillment.load_plan_vehicle (id, load_plan_id, seq, vehicle_type_id, vehicle_code, vehicle_kind,
                                           inner_length_mm, inner_width_mm, inner_height_mm, max_payload_kg)
SELECT md5('qa99m:veh')::uuid, md5('qa99m:plan')::uuid, 1, t.id, t.code, t.kind, t.inner_length_mm, t.inner_width_mm,
       t.inner_height_mm, t.max_payload_kg
  FROM fulfillment.vehicle_type t WHERE t.code = 'TRUCK-2T5';
INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, status, load_plan_vehicle_id)
VALUES (md5('qa99m:load')::uuid, 'LD-QA-99M', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'PLANNED',
        md5('qa99m:veh')::uuid);
INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, carrier_id, status, cancelled_at, cancel_reason)
VALUES (md5('qa99m:load2')::uuid, 'LD-QA-99M2', gen_random_uuid(), md5('demo:wh:HCM')::uuid, md5('carrier:GHN')::uuid,
        'CANCELLED', NOW(), 'qa');

\echo '--- the booked price of a load (ck_dispatch_load_booked_price, ck_dispatch_load_price_planned)'
SELECT pg_temp.expect_fail_by('M1 a price on a load still PLANNED', 'ck_dispatch_load_price_planned', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = 1900000, booked_price_at = NOW()
     WHERE id = md5('qa99m:load')::uuid $q$);
UPDATE fulfillment.dispatch_load SET status = 'VEHICLE_BOOKED', carrier_id = md5('carrier:GHN')::uuid,
       booked_at = NOW(), booked_by = md5('demo:user:editor')::uuid WHERE id = md5('qa99m:load')::uuid;
SELECT pg_temp.expect_fail_by('M2 a price without the time it was recorded', 'ck_dispatch_load_booked_price', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = 1900000 WHERE id = md5('qa99m:load')::uuid $q$);
SELECT pg_temp.expect_fail_by('M3 a time without a price', 'ck_dispatch_load_booked_price', $q$
    UPDATE fulfillment.dispatch_load SET booked_price_at = NOW() WHERE id = md5('qa99m:load')::uuid $q$);
SELECT pg_temp.expect_fail_by('M4 a negative price', 'ck_dispatch_load_booked_price', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = -1, booked_price_at = NOW()
     WHERE id = md5('qa99m:load')::uuid $q$);
SELECT pg_temp.expect_true('M5 a booked load without a price (booked before prices were recorded) is allowed', (
    SELECT status = 'VEHICLE_BOOKED' AND booked_price IS NULL AND booked_price_at IS NULL
      FROM fulfillment.dispatch_load WHERE id = md5('qa99m:load')::uuid));
SELECT pg_temp.expect_ok('M6 the agreed price with the time it was recorded', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = 1900000, booked_price_at = NOW()
     WHERE id = md5('qa99m:load')::uuid $q$);
SELECT pg_temp.expect_ok('M7 a price of zero (a free trip) is a price', $q$
    UPDATE fulfillment.dispatch_load SET booked_price = 0 WHERE id = md5('qa99m:load')::uuid $q$);
SELECT pg_temp.expect_fail_by('M8 back to PLANNED keeping the price', 'ck_dispatch_load_price_planned', $q$
    UPDATE fulfillment.dispatch_load SET status = 'PLANNED', carrier_id = NULL, booked_at = NULL, booked_by = NULL
     WHERE id = md5('qa99m:load')::uuid $q$);

\echo '--- the price of a cancelled booking (ck_load_booking_cancellation_price)'
SELECT pg_temp.expect_fail_by('C1 a cancelled booking with a negative price', 'ck_load_booking_cancellation_price', $q$
    INSERT INTO fulfillment.load_booking_cancellation (id, load_id, carrier_id, cancelled_at, reason, booked_price)
    VALUES (gen_random_uuid(), md5('qa99m:load')::uuid, md5('carrier:GHN')::uuid, NOW(), 'Xe không tới', -1) $q$);
SELECT pg_temp.expect_ok('C2 a cancelled booking keeps its price', $q$
    INSERT INTO fulfillment.load_booking_cancellation (id, load_id, carrier_id, cancelled_at, reason, booked_price)
    VALUES (gen_random_uuid(), md5('qa99m:load')::uuid, md5('carrier:GHN')::uuid, NOW(), 'Xe không tới', 1900000) $q$);
SELECT pg_temp.expect_ok('C3 a cancelled booking that had no price', $q$
    INSERT INTO fulfillment.load_booking_cancellation (id, load_id, carrier_id, cancelled_at, reason)
    VALUES (gen_random_uuid(), md5('qa99m:load')::uuid, md5('carrier:GHN')::uuid, NOW(), 'Xe không tới') $q$);

\echo '--- the journey milestones typed by the warehouse manager (09 §4.5)'
SELECT pg_temp.expect_ok('T1 a vehicle picked up, typed by the warehouse manager', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, carrier_reported_at, recorded_at, recorded_by)
    VALUES (md5('qa99m:ms1')::uuid, md5('qa99m:load')::uuid, 'PICKED_UP', NOW() - INTERVAL '1 hour', NOW(),
            md5('demo:user:editor')::uuid) $q$);
SELECT pg_temp.expect_ok('T2 on its way', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, carrier_reported_at, recorded_at, recorded_by)
    VALUES (md5('qa99m:ms2')::uuid, md5('qa99m:load')::uuid, 'IN_TRANSIT', NOW(), NOW(),
            md5('demo:user:editor')::uuid) $q$);
SELECT pg_temp.expect_fail_by('T3 the same milestone twice for one load', 'uk_tracking_milestone', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, carrier_reported_at, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99m:load')::uuid, 'PICKED_UP', NOW(), NOW(), md5('demo:user:editor')::uuid) $q$);
SELECT pg_temp.expect_fail_by('T4 RETURNED: only a webhook could report it', 'ck_tracking_milestone_kind', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, carrier_reported_at, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99m:load')::uuid, 'RETURNED', NOW(), NOW(), md5('demo:user:editor')::uuid) $q$);
SELECT pg_temp.expect_fail_by('T5 RETURNING likewise', 'ck_tracking_milestone_kind', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, carrier_reported_at, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99m:load')::uuid, 'RETURNING', NOW(), NOW(), md5('demo:user:editor')::uuid) $q$);
SELECT pg_temp.expect_fail_by('T6 typed by a user the system does not know', 'fk_tracking_milestone_recorded_by', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, carrier_reported_at, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), md5('qa99m:load2')::uuid, 'IN_TRANSIT',
            NOW(), NOW(), gen_random_uuid()) $q$);
SELECT pg_temp.expect_fail_by('T7 a milestone of a load that does not exist', 'fk_tracking_milestone_load', $q$
    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, carrier_reported_at, recorded_at, recorded_by)
    VALUES (gen_random_uuid(), gen_random_uuid(), 'PICKED_UP', NOW(), NOW(), md5('demo:user:editor')::uuid) $q$);
SELECT pg_temp.expect_fail_by('T8 a milestone rewritten (append-only)', 'append-only', $q$
    UPDATE fulfillment.tracking_milestone SET carrier_reported_at = NOW() WHERE id = md5('qa99m:ms1')::uuid $q$);
SELECT pg_temp.expect_fail_by('T9 a milestone deleted (append-only)', 'append-only', $q$
    DELETE FROM fulfillment.tracking_milestone WHERE id = md5('qa99m:ms1')::uuid $q$);

\echo '--- the carrier integration is gone'
SELECT pg_temp.expect_true('G1 none of its tables exists', NOT EXISTS (
    SELECT 1 FROM information_schema.tables
     WHERE (table_schema, table_name) IN (
         ('fulfillment', 'carrier_api_call'), ('fulfillment', 'carrier_booking'), ('fulfillment', 'carrier_service_code'),
         ('fulfillment', 'carrier_pickup_point'), ('fulfillment', 'carrier_event'),
         ('fulfillment', 'delivery_outcome_import'), ('fulfillment', 'delivery_outcome_import_row'),
         ('fulfillment', 'freight_overrun_review'), ('ordering', 'quote_shipping_estimate'),
         ('ordering', 'freight_budget_setting'), ('ordering', 'freight_budget_setting_change'),
         ('ordering', 'delivery_failure_fee_suggestion'))));
SELECT pg_temp.expect_true('G2 the carrier event guard function is gone', NOT EXISTS (
    SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
     WHERE n.nspname = 'fulfillment' AND p.proname = 'carrier_event_guard'));
SELECT pg_temp.expect_true('G3 none of its columns exists', NOT EXISTS (
    SELECT 1 FROM information_schema.columns
     WHERE (table_schema, table_name, column_name) IN (
         ('fulfillment', 'carrier', 'connection_type'), ('fulfillment', 'carrier', 'webhook_enabled'),
         ('fulfillment', 'carrier', 'webhook_secret_sealed'), ('fulfillment', 'carrier', 'webhook_auth_header'),
         ('fulfillment', 'carrier', 'webhook_auth_value_sealed'), ('fulfillment', 'carrier', 'webhook_auth_value_next_sealed'),
         ('fulfillment', 'carrier', 'api_environment'), ('fulfillment', 'carrier', 'api_account'),
         ('fulfillment', 'carrier', 'api_key_sealed'), ('fulfillment', 'carrier', 'failure_reason_map'),
         ('fulfillment', 'dispatch_load', 'booked_price_vat'), ('fulfillment', 'dispatch_load', 'booked_price_source'),
         ('fulfillment', 'dispatch_load', 'freight_budget'), ('fulfillment', 'dispatch_load', 'freight_budget_status'),
         ('fulfillment', 'dispatch_load', 'overrun_threshold_percent'), ('fulfillment', 'dispatch_load', 'overrun_review_id'),
         ('fulfillment', 'load_booking_cancellation', 'booked_price_source'),
         ('fulfillment', 'load_booking_cancellation', 'freight_budget'),
         ('fulfillment', 'tracking_milestone', 'source'), ('fulfillment', 'tracking_milestone', 'carrier_event_id'),
         ('fulfillment', 'shipment_pod_file', 'carrier_event_id'),
         ('fulfillment', 'shipment_event', 'carrier_event_id'), ('fulfillment', 'shipment_event', 'raw_payload'),
         ('ordering', 'quote_line', 'freight_budget_per_carton'), ('ordering', 'order_line', 'freight_budget_per_carton'),
         ('ordering', 'delivery_failure_case', 'fee_suggestion_id'),
         ('ordering', 'delivery_failure_case', 'redelivery_fee_suggested'),
         ('ordering', 'customer_order', 'shipping_latitude'), ('ordering', 'customer_order', 'shipping_longitude'),
         ('ordering', 'customer_order', 'shipping_geo_source'), ('ordering', 'customer_order', 'billing_latitude'),
         ('ordering', 'customer_order', 'billing_longitude'), ('ordering', 'customer_order', 'billing_geo_source'),
         ('ordering', 'order_address_change', 'previous_latitude'), ('ordering', 'order_address_change', 'previous_longitude'),
         ('ordering', 'order_address_change', 'previous_geo_source'), ('ordering', 'order_address_change', 'new_latitude'),
         ('ordering', 'order_address_change', 'new_longitude'), ('ordering', 'order_address_change', 'new_geo_source'),
         ('ordering', 'quote', 'delivery_latitude'), ('ordering', 'quote', 'delivery_longitude'),
         ('ordering', 'quote', 'delivery_geo_source'),
         ('customer', 'address', 'latitude'), ('customer', 'address', 'longitude'), ('customer', 'address', 'geo_source'))));
SELECT pg_temp.expect_true('G4 a carrier is a catalogue entry: code, name, contact, phone, status and the audit columns',
    (SELECT array_agg(column_name::text ORDER BY column_name) FROM information_schema.columns
      WHERE table_schema = 'fulfillment' AND table_name = 'carrier')
    = ARRAY['code', 'contact_name', 'contact_phone', 'created_at', 'created_by', 'id', 'last_modified_at',
            'last_modified_by', 'name', 'status', 'version']);
SELECT pg_temp.expect_true('G5 the milestone has recorded_by and keeps only the two kinds', EXISTS (
    SELECT 1 FROM information_schema.columns
     WHERE table_schema = 'fulfillment' AND table_name = 'tracking_milestone' AND column_name = 'recorded_by')
    AND (SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'ck_tracking_milestone_kind')
        LIKE '%PICKED_UP%IN_TRANSIT%'
    AND (SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'ck_tracking_milestone_kind')
        NOT LIKE '%RETURN%');
SELECT pg_temp.expect_true('G6 the notifications of the removed features and the sweeper''s lock are gone', NOT EXISTS (
    SELECT 1 FROM notification.user_notification WHERE category IN ('CARRIER_BOOKING', 'FREIGHT_OVERRUN'))
    AND NOT EXISTS (SELECT 1 FROM platform.shedlock WHERE name = 'fulfillment.settleCarrierBookings'));

\echo '--- the permissions of the removed features are gone; the manual milestone has its own'
SELECT pg_temp.expect_true('H1 no permission of a removed feature is left, nor granted to a role', NOT EXISTS (
    SELECT 1 FROM identity.permission
     WHERE resource IN ('fulfillment-carrier-events', 'fulfillment-delivery-outcome-imports',
                        'fulfillment-freight-overruns', 'reporting-freight-pnl', 'sales-quote-shipping-estimates',
                        'sales-freight-budget-settings', 'address-suggestions')));
SELECT pg_temp.expect_true('H2 the manual milestone is the warehouse manager''s and the administrator''s alone',
    pg_temp.holders('fulfillment-tracking-milestones:UPDATE') = ARRAY['SYSTEM_ADMIN', 'WAREHOUSE_MANAGER']
    AND (SELECT count(*) FROM identity.permission WHERE code = 'fulfillment-tracking-milestones:UPDATE'
            AND resource = 'fulfillment-tracking-milestones' AND action = 'UPDATE') = 1
    AND NOT EXISTS (SELECT 1 FROM identity.role_permission rp
                      JOIN identity.permission p ON p.id = rp.permission_id
                      JOIN identity.app_role r ON r.id = rp.role_id
                     WHERE p.code = 'fulfillment-tracking-milestones:UPDATE' AND NOT r.is_system));
SELECT pg_temp.expect_true('H3 the roles that gained it moved their version', NOT EXISTS (
    SELECT 1 FROM identity.app_role r
     WHERE r.code IN ('WAREHOUSE_MANAGER', 'SYSTEM_ADMIN') AND r.is_system
       AND (r.version < 1 OR r.last_modified_at IS NULL)));

ROLLBACK;
\echo 'PASS 99_manual_shipping'
