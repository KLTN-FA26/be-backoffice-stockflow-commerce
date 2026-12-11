-- =============================================================================
-- Adversarial checks + happy paths: the driver profiles by warehouse (kltn-docs 09 BR-48; V20270328000100..000500).
-- Needs the demo seed. Rolled back at the end.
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

\echo '--- the DRIVER role'
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM identity.app_role WHERE code = 'DRIVER' AND is_system AND data_scope = 'WAREHOUSE'
                   AND id = 'a0000001-0000-4000-8000-00000000000e') THEN
        RAISE EXCEPTION 'FAIL  R1 the system role DRIVER is missing or not warehouse-bound';
    END IF;
    -- V20270330000300 (delivery round P4): the driver holds exactly its own trips on the app.
    IF (SELECT array_agg(p.code::text ORDER BY p.code) FROM identity.role_permission rp
          JOIN identity.app_role r ON r.id = rp.role_id JOIN identity.permission p ON p.id = rp.permission_id
         WHERE r.code = 'DRIVER') IS DISTINCT FROM ARRAY['driver-trips:READ', 'driver-trips:UPDATE',
                                                         'driver-trips:VIEW_PAGE'] THEN
        RAISE EXCEPTION 'FAIL  R2 DRIVER holds something else than its own trips';
    END IF;
    RAISE NOTICE 'ok    R1 R2 DRIVER is a warehouse-bound system role holding its own trips only';
END $$;

\echo '--- driver_profile'
SELECT pg_temp.expect_ok('P1 a profile of a new account at HCM', $q$
    WITH u AS (
        INSERT INTO identity.app_user (id, username, email, full_name, status, version, created_at)
        VALUES (md5('qa:driver:user')::uuid, 'qa.driver', 'qa.driver@stockflow.local', 'QA', 'ACTIVE', 0, NOW())
        RETURNING id)
    INSERT INTO fulfillment.driver_profile (id, user_id, warehouse_id, license_class, phone, status)
    SELECT md5('qa:driver:1')::uuid, u.id, w.id, 'C', '+84912345678', 'ACTIVE'
      FROM u, warehouse.warehouse w WHERE w.prefix = 'HCM'
$q$);
SELECT pg_temp.expect_fail('P2 a second profile of the same account (uk_driver_profile_user)', $q$
    INSERT INTO fulfillment.driver_profile (id, user_id, warehouse_id, license_class, phone, status)
    SELECT gen_random_uuid(), user_id, warehouse_id, 'C', '0912345678', 'ACTIVE'
      FROM fulfillment.driver_profile WHERE id = md5('qa:driver:1')::uuid
$q$);
SELECT pg_temp.expect_fail('P3 a licence class outside the 2024 law', $q$
    UPDATE fulfillment.driver_profile SET license_class = 'A1' WHERE id = md5('qa:driver:1')::uuid
$q$);
SELECT pg_temp.expect_fail('P4 a status outside ACTIVE / INACTIVE', $q$
    UPDATE fulfillment.driver_profile SET status = 'ON_TRIP' WHERE id = md5('qa:driver:1')::uuid
$q$);
SELECT pg_temp.expect_fail('P5 a phone with separators', $q$
    UPDATE fulfillment.driver_profile SET phone = '0912-345-678' WHERE id = md5('qa:driver:1')::uuid
$q$);
SELECT pg_temp.expect_fail('P6 a phone of too few digits', $q$
    UPDATE fulfillment.driver_profile SET phone = '1234567' WHERE id = md5('qa:driver:1')::uuid
$q$);
SELECT pg_temp.expect_fail('P7 an account that does not exist (fk_driver_profile_user)', $q$
    INSERT INTO fulfillment.driver_profile (id, user_id, warehouse_id, license_class, phone, status)
    SELECT gen_random_uuid(), gen_random_uuid(), warehouse_id, 'C', '0912345678', 'ACTIVE'
      FROM fulfillment.driver_profile WHERE id = md5('qa:driver:1')::uuid
$q$);
SELECT pg_temp.expect_fail('P8 a warehouse that does not exist (fk_driver_profile_warehouse)', $q$
    UPDATE fulfillment.driver_profile SET warehouse_id = gen_random_uuid() WHERE id = md5('qa:driver:1')::uuid
$q$);

\echo '--- driver_profile_change'
SELECT pg_temp.expect_ok('C1 a transfer names where from and why', $q$
    INSERT INTO fulfillment.driver_profile_change (id, driver_profile_id, kind, warehouse_id, from_warehouse_id,
        license_class, phone, status, reason)
    SELECT md5('qa:driver:change:1')::uuid, p.id, 'TRANSFERRED', p.warehouse_id, p.warehouse_id, p.license_class,
        p.phone, p.status, 'QA'
      FROM fulfillment.driver_profile p WHERE p.id = md5('qa:driver:1')::uuid
$q$);
SELECT pg_temp.expect_fail('C2 a transfer without a reason (ck_driver_profile_change_transfer)', $q$
    INSERT INTO fulfillment.driver_profile_change (id, driver_profile_id, kind, warehouse_id, from_warehouse_id,
        license_class, phone, status)
    SELECT gen_random_uuid(), p.id, 'TRANSFERRED', p.warehouse_id, p.warehouse_id, p.license_class, p.phone, p.status
      FROM fulfillment.driver_profile p WHERE p.id = md5('qa:driver:1')::uuid
$q$);
SELECT pg_temp.expect_fail('C3 an update that names a source warehouse', $q$
    INSERT INTO fulfillment.driver_profile_change (id, driver_profile_id, kind, warehouse_id, from_warehouse_id,
        license_class, phone, status)
    SELECT gen_random_uuid(), p.id, 'UPDATED', p.warehouse_id, p.warehouse_id, p.license_class, p.phone, p.status
      FROM fulfillment.driver_profile p WHERE p.id = md5('qa:driver:1')::uuid
$q$);
SELECT pg_temp.expect_fail('C4 a driver stopped without a reason (ck_driver_profile_change_reason)', $q$
    INSERT INTO fulfillment.driver_profile_change (id, driver_profile_id, kind, warehouse_id, license_class, phone,
        status)
    SELECT gen_random_uuid(), p.id, 'STATUS', p.warehouse_id, p.license_class, p.phone, 'INACTIVE'
      FROM fulfillment.driver_profile p WHERE p.id = md5('qa:driver:1')::uuid
$q$);
SELECT pg_temp.expect_fail('C5 a reason on a plain update', $q$
    INSERT INTO fulfillment.driver_profile_change (id, driver_profile_id, kind, warehouse_id, license_class, phone,
        status, reason)
    SELECT gen_random_uuid(), p.id, 'UPDATED', p.warehouse_id, p.license_class, p.phone, p.status, 'QA'
      FROM fulfillment.driver_profile p WHERE p.id = md5('qa:driver:1')::uuid
$q$);
SELECT pg_temp.expect_fail('C6 an unknown kind', $q$
    INSERT INTO fulfillment.driver_profile_change (id, driver_profile_id, kind, warehouse_id, license_class, phone,
        status)
    SELECT gen_random_uuid(), p.id, 'DELETED', p.warehouse_id, p.license_class, p.phone, p.status
      FROM fulfillment.driver_profile p WHERE p.id = md5('qa:driver:1')::uuid
$q$);
SELECT pg_temp.expect_fail('C7 a log row naming a warehouse that does not exist (fk_driver_profile_change_from_warehouse)', $q$
    INSERT INTO fulfillment.driver_profile_change (id, driver_profile_id, kind, warehouse_id, from_warehouse_id,
        license_class, phone, status, reason)
    SELECT gen_random_uuid(), p.id, 'TRANSFERRED', p.warehouse_id, gen_random_uuid(), p.license_class, p.phone,
        p.status, 'QA'
      FROM fulfillment.driver_profile p WHERE p.id = md5('qa:driver:1')::uuid
$q$);
SELECT pg_temp.expect_fail('C8 a log row naming a user that does not exist (fk_driver_profile_change_changed_by)', $q$
    INSERT INTO fulfillment.driver_profile_change (id, driver_profile_id, kind, warehouse_id, license_class, phone,
        status, changed_by_user_id)
    SELECT gen_random_uuid(), p.id, 'UPDATED', p.warehouse_id, p.license_class, p.phone, p.status, gen_random_uuid()
      FROM fulfillment.driver_profile p WHERE p.id = md5('qa:driver:1')::uuid
$q$);
SELECT pg_temp.expect_fail('C9 the log is append-only: no update', $q$
    UPDATE fulfillment.driver_profile_change SET reason = 'changed' WHERE id = md5('qa:driver:change:1')::uuid
$q$);
SELECT pg_temp.expect_fail('C10 the log is append-only: no delete', $q$
    DELETE FROM fulfillment.driver_profile_change WHERE id = md5('qa:driver:change:1')::uuid
$q$);

\echo '--- demo seed: every active warehouse has two drivers of its own'
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM warehouse.warehouse w WHERE w.status = 'ACTIVE'
               AND (SELECT count(*) FROM fulfillment.driver_profile p
                      JOIN identity.user_warehouse uw ON uw.user_id = p.user_id AND uw.warehouse_id = p.warehouse_id
                      JOIN identity.user_role ur ON ur.user_id = p.user_id
                      JOIN identity.app_role r ON r.id = ur.role_id AND r.code = 'DRIVER'
                     WHERE p.warehouse_id = w.id AND p.created_by = 'flyway') < 2) THEN
        RAISE EXCEPTION 'FAIL  D1 an active demo warehouse with fewer than two seeded drivers';
    END IF;
    RAISE NOTICE 'ok    D1 every active demo warehouse has two DRIVER accounts with a profile';
END $$;

ROLLBACK;
