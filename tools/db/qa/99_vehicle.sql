-- =============================================================================
-- Adversarial checks + happy paths: the company's vehicles by warehouse (kltn-docs 09 BR-48; V20270327000100).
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

\echo '--- vehicle'
SELECT pg_temp.expect_ok('V1 a truck of the HCM warehouse', $q$
    INSERT INTO fulfillment.vehicle (id, plate, plate_key, vehicle_type_id, warehouse_id, status)
    SELECT md5('qa:vehicle:1')::uuid, 'QA9-123.45', 'QA912345', t.id, w.id, 'AVAILABLE'
      FROM fulfillment.vehicle_type t, warehouse.warehouse w WHERE t.code = 'TRUCK-5T' AND w.prefix = 'HCM'
$q$);
SELECT pg_temp.expect_fail('V2 the same plate written another way (uk_vehicle_plate_key)', $q$
    INSERT INTO fulfillment.vehicle (id, plate, plate_key, vehicle_type_id, warehouse_id, status)
    SELECT gen_random_uuid(), 'QA9 12345', 'QA912345', vehicle_type_id, warehouse_id, 'AVAILABLE'
      FROM fulfillment.vehicle WHERE id = md5('qa:vehicle:1')::uuid
$q$);
SELECT pg_temp.expect_fail('V3 a status outside AVAILABLE / MAINTENANCE / INACTIVE', $q$
    UPDATE fulfillment.vehicle SET status = 'ON_TRIP' WHERE id = md5('qa:vehicle:1')::uuid
$q$);
SELECT pg_temp.expect_fail('V4 a plate key with signs or too short', $q$
    UPDATE fulfillment.vehicle SET plate_key = 'QA-1' WHERE id = md5('qa:vehicle:1')::uuid
$q$);
SELECT pg_temp.expect_fail('V5 a warehouse that does not exist', $q$
    UPDATE fulfillment.vehicle SET warehouse_id = gen_random_uuid() WHERE id = md5('qa:vehicle:1')::uuid
$q$);
SELECT pg_temp.expect_fail('V6 a vehicle type that does not exist', $q$
    UPDATE fulfillment.vehicle SET vehicle_type_id = gen_random_uuid() WHERE id = md5('qa:vehicle:1')::uuid
$q$);

\echo '--- vehicle_change'
SELECT pg_temp.expect_ok('C1 a transfer names where from and why', $q$
    INSERT INTO fulfillment.vehicle_change (id, vehicle_id, kind, plate, vehicle_type_id, warehouse_id,
        from_warehouse_id, status, reason)
    SELECT gen_random_uuid(), v.id, 'TRANSFERRED', v.plate, v.vehicle_type_id, v.warehouse_id, v.warehouse_id,
        v.status, 'QA'
      FROM fulfillment.vehicle v WHERE v.id = md5('qa:vehicle:1')::uuid
$q$);
SELECT pg_temp.expect_fail('C2 a transfer without a reason (ck_vehicle_change_transfer)', $q$
    INSERT INTO fulfillment.vehicle_change (id, vehicle_id, kind, plate, vehicle_type_id, warehouse_id,
        from_warehouse_id, status)
    SELECT gen_random_uuid(), v.id, 'TRANSFERRED', v.plate, v.vehicle_type_id, v.warehouse_id, v.warehouse_id,
        v.status
      FROM fulfillment.vehicle v WHERE v.id = md5('qa:vehicle:1')::uuid
$q$);
SELECT pg_temp.expect_fail('C3 an update that names a source warehouse', $q$
    INSERT INTO fulfillment.vehicle_change (id, vehicle_id, kind, plate, vehicle_type_id, warehouse_id,
        from_warehouse_id, status, reason)
    SELECT gen_random_uuid(), v.id, 'UPDATED', v.plate, v.vehicle_type_id, v.warehouse_id, v.warehouse_id,
        v.status, 'QA'
      FROM fulfillment.vehicle v WHERE v.id = md5('qa:vehicle:1')::uuid
$q$);
SELECT pg_temp.expect_fail('C4 an unknown kind', $q$
    INSERT INTO fulfillment.vehicle_change (id, vehicle_id, kind, plate, vehicle_type_id, warehouse_id, status)
    SELECT gen_random_uuid(), v.id, 'DELETED', v.plate, v.vehicle_type_id, v.warehouse_id, v.status
      FROM fulfillment.vehicle v WHERE v.id = md5('qa:vehicle:1')::uuid
$q$);

SELECT pg_temp.expect_fail('C5 a log row naming a warehouse that does not exist (fk_vehicle_change_from_warehouse)', $q$
    INSERT INTO fulfillment.vehicle_change (id, vehicle_id, kind, plate, vehicle_type_id, warehouse_id,
        from_warehouse_id, status, reason)
    SELECT gen_random_uuid(), v.id, 'TRANSFERRED', v.plate, v.vehicle_type_id, v.warehouse_id, gen_random_uuid(),
        v.status, 'QA'
      FROM fulfillment.vehicle v WHERE v.id = md5('qa:vehicle:1')::uuid
$q$);
SELECT pg_temp.expect_fail('C6 a log row naming a user that does not exist (fk_vehicle_change_changed_by)', $q$
    INSERT INTO fulfillment.vehicle_change (id, vehicle_id, kind, plate, vehicle_type_id, warehouse_id, status,
        changed_by_user_id)
    SELECT gen_random_uuid(), v.id, 'UPDATED', v.plate, v.vehicle_type_id, v.warehouse_id, v.status, gen_random_uuid()
      FROM fulfillment.vehicle v WHERE v.id = md5('qa:vehicle:1')::uuid
$q$);

\echo '--- demo seed: every warehouse has the seeded fleet'
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM warehouse.warehouse w WHERE length(w.prefix) <= 7
               AND NOT EXISTS (SELECT 1 FROM fulfillment.vehicle v WHERE v.warehouse_id = w.id)) THEN
        RAISE EXCEPTION 'FAIL  D1 a demo warehouse without vehicles';
    END IF;
    RAISE NOTICE 'ok    D1 every demo warehouse has vehicles';
END $$;

ROLLBACK;
