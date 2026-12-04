-- =============================================================================
-- Adversarial checks + happy paths: fulfillment.load_plan_preview (XEP-THU, V20270222000500): a calculation shown before
-- it is stored. The kind decides what else a row carries (a vehicle names its vehicle, inputs belong to PLAN_WITH_INPUTS
-- only), the answer is a JSON object, the time to live runs forward, and a row cannot point at a plan or a user that does
-- not exist; a plan that goes takes its previews with it. Needs the demo seed (its history holds a load plan and users).
-- Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;

CREATE FUNCTION pg_temp.expect_fail(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        RAISE NOTICE 'ok    %  [%]', label, left(SQLERRM, 110);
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

CREATE FUNCTION pg_temp.expect_fail_by(label TEXT, rule TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM NOT LIKE '%' || rule || '%' THEN
            RAISE EXCEPTION 'FAIL  %: refused, but not by % - %', label, rule, SQLERRM;
        END IF;
        RAISE NOTICE 'ok    %  [%]', label, rule;
        RETURN;
    END;
    RAISE EXCEPTION 'FAIL  %: the database accepted it', label;
END $$;

-- A plan of its own, so that deleting it below touches nothing the seed's history holds.
INSERT INTO fulfillment.load_plan (id, code, request_id, warehouse_id, status, consolidation_allowed)
SELECT md5('qa:preview:plan')::uuid, 'LP-QA-PREVIEW', gen_random_uuid(), warehouse_id, 'DRAFT', TRUE
  FROM fulfillment.load_plan ORDER BY id LIMIT 1;

\echo '--- load_plan_preview: what a row may be'
SELECT pg_temp.expect_ok('LPP1 a whole-plan preview', $q$
    INSERT INTO fulfillment.load_plan_preview (id, load_plan_id, kind, base_version, result, created_by, created_at, expires_at)
    SELECT md5('qa:preview:1')::uuid, md5('qa:preview:plan')::uuid, 'PLAN', 4, '{"result":{}}'::jsonb,
           (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), NOW(), NOW() + INTERVAL '30 minutes' $q$);
SELECT pg_temp.expect_ok('LPP2 a vehicle preview names its vehicle', $q$
    INSERT INTO fulfillment.load_plan_preview (id, load_plan_id, kind, vehicle_seq, base_version, result, created_by, created_at, expires_at)
    SELECT md5('qa:preview:2')::uuid, md5('qa:preview:plan')::uuid, 'VEHICLE', 2, 4, '{"result":{}}'::jsonb,
           (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), NOW(), NOW() + INTERVAL '30 minutes' $q$);
SELECT pg_temp.expect_ok('LPP3 a preview with inputs carries them', $q$
    INSERT INTO fulfillment.load_plan_preview (id, load_plan_id, kind, base_version, inputs, result, created_by, created_at, expires_at)
    SELECT md5('qa:preview:3')::uuid, md5('qa:preview:plan')::uuid, 'PLAN_WITH_INPUTS', 4,
           '{"shipmentIds":[],"vehicleTypeIds":[]}'::jsonb, '{"result":{}}'::jsonb,
           (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), NOW(), NOW() + INTERVAL '30 minutes' $q$);
SELECT pg_temp.expect_fail_by('LPP4 an unknown kind', 'ck_load_plan_preview_kind', $q$
    INSERT INTO fulfillment.load_plan_preview (id, load_plan_id, kind, base_version, result, created_by, created_at, expires_at)
    SELECT gen_random_uuid(), md5('qa:preview:plan')::uuid, 'MANUAL', 4, '{}'::jsonb,
           (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), NOW(), NOW() + INTERVAL '30 minutes' $q$);
SELECT pg_temp.expect_fail_by('LPP5 a vehicle preview without its vehicle', 'ck_load_plan_preview_vehicle', $q$
    INSERT INTO fulfillment.load_plan_preview (id, load_plan_id, kind, base_version, result, created_by, created_at, expires_at)
    SELECT gen_random_uuid(), md5('qa:preview:plan')::uuid, 'VEHICLE', 4, '{}'::jsonb,
           (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), NOW(), NOW() + INTERVAL '30 minutes' $q$);
SELECT pg_temp.expect_fail_by('LPP6 a whole-plan preview naming a vehicle', 'ck_load_plan_preview_vehicle', $q$
    INSERT INTO fulfillment.load_plan_preview (id, load_plan_id, kind, vehicle_seq, base_version, result, created_by, created_at, expires_at)
    SELECT gen_random_uuid(), md5('qa:preview:plan')::uuid, 'PLAN', 1, 4, '{}'::jsonb,
           (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), NOW(), NOW() + INTERVAL '30 minutes' $q$);
SELECT pg_temp.expect_fail_by('LPP7 a preview with inputs but no inputs', 'ck_load_plan_preview_inputs', $q$
    INSERT INTO fulfillment.load_plan_preview (id, load_plan_id, kind, base_version, result, created_by, created_at, expires_at)
    SELECT gen_random_uuid(), md5('qa:preview:plan')::uuid, 'PLAN_WITH_INPUTS', 4, '{}'::jsonb,
           (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), NOW(), NOW() + INTERVAL '30 minutes' $q$);
SELECT pg_temp.expect_fail_by('LPP8 inputs on a preview that has none to apply', 'ck_load_plan_preview_inputs', $q$
    INSERT INTO fulfillment.load_plan_preview (id, load_plan_id, kind, base_version, inputs, result, created_by, created_at, expires_at)
    SELECT gen_random_uuid(), md5('qa:preview:plan')::uuid, 'PLAN', 4, '{}'::jsonb, '{}'::jsonb,
           (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), NOW(), NOW() + INTERVAL '30 minutes' $q$);
SELECT pg_temp.expect_fail_by('LPP9 an answer that is not a JSON object', 'ck_load_plan_preview_result', $q$
    INSERT INTO fulfillment.load_plan_preview (id, load_plan_id, kind, base_version, result, created_by, created_at, expires_at)
    SELECT gen_random_uuid(), md5('qa:preview:plan')::uuid, 'PLAN', 4, '[1]'::jsonb,
           (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), NOW(), NOW() + INTERVAL '30 minutes' $q$);
SELECT pg_temp.expect_fail_by('LPP10 a time to live that is already over', 'ck_load_plan_preview_expiry', $q$
    INSERT INTO fulfillment.load_plan_preview (id, load_plan_id, kind, base_version, result, created_by, created_at, expires_at)
    SELECT gen_random_uuid(), md5('qa:preview:plan')::uuid, 'PLAN', 4, '{}'::jsonb,
           (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), NOW(), NOW() - INTERVAL '1 minute' $q$);
SELECT pg_temp.expect_fail_by('LPP11 a plan that does not exist', 'fk_load_plan_preview_plan', $q$
    INSERT INTO fulfillment.load_plan_preview (id, load_plan_id, kind, base_version, result, created_by, created_at, expires_at)
    SELECT gen_random_uuid(), gen_random_uuid(), 'PLAN', 4, '{}'::jsonb,
           (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), NOW(), NOW() + INTERVAL '30 minutes' $q$);
SELECT pg_temp.expect_fail_by('LPP12 a creator that does not exist', 'fk_load_plan_preview_created_by', $q$
    INSERT INTO fulfillment.load_plan_preview (id, load_plan_id, kind, base_version, result, created_by, created_at, expires_at)
    SELECT gen_random_uuid(), md5('qa:preview:plan')::uuid, 'PLAN', 4, '{}'::jsonb, gen_random_uuid(), NOW(),
           NOW() + INTERVAL '30 minutes' $q$);
SELECT pg_temp.expect_fail_by('LPP13 no answer', 'result', $q$
    INSERT INTO fulfillment.load_plan_preview (id, load_plan_id, kind, base_version, created_by, created_at, expires_at)
    SELECT gen_random_uuid(), md5('qa:preview:plan')::uuid, 'PLAN', 4,
           (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), NOW(), NOW() + INTERVAL '30 minutes' $q$);

\echo '--- a plan that goes takes its previews with it'
SELECT pg_temp.expect_ok('LPP14 deleting the plan deletes its previews', $q$
    DELETE FROM fulfillment.load_plan WHERE id = md5('qa:preview:plan')::uuid $q$);
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM fulfillment.load_plan_preview WHERE load_plan_id = md5('qa:preview:plan')::uuid) THEN
        RAISE EXCEPTION 'FAIL  LPP15 a preview outlived its plan';
    END IF;
    RAISE NOTICE 'ok    LPP15 no preview outlived its plan';
END $$;

ROLLBACK;
