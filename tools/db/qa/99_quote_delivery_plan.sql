-- =============================================================================
-- Adversarial checks + happy paths: the delivery plan of a quote (HOP-DONG-API-2 QF, V20270131000300) - planned
-- deliveries 1..20 or none, the delivery province as a code with its name, both or neither, never blank. Needs the
-- demo seed. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
-- These fixtures draw quotes up with no project and lines of any SKU: they stand for legacy quotes (V20270301000100),
-- which is what the new column's default says inside this rolled-back transaction.
ALTER TABLE ordering.quote ALTER COLUMN legacy_no_project SET DEFAULT true;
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

-- Fixture: a draft quote of the first customer, with no plan.
INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until)
SELECT md5('qa99qdp:quote')::uuid, 'QT-QA-QDP-1', gen_random_uuid(), c.id, 'DRAFT', NOW() + interval '7 days'
  FROM customer.customer c ORDER BY c.id LIMIT 1;

\echo '--- planned deliveries: 1..20 or none (ck_quote_planned_delivery_batches)'
SELECT pg_temp.expect_fail('QDP1 0 planned deliveries', $q$
    UPDATE ordering.quote SET planned_delivery_batches = 0 WHERE id = md5('qa99qdp:quote')::uuid $q$);
SELECT pg_temp.expect_fail('QDP2 21 planned deliveries, above the most a contract schedules', $q$
    UPDATE ordering.quote SET planned_delivery_batches = 21 WHERE id = md5('qa99qdp:quote')::uuid $q$);
SELECT pg_temp.expect_fail('QDP3 a negative count', $q$
    UPDATE ordering.quote SET planned_delivery_batches = -1 WHERE id = md5('qa99qdp:quote')::uuid $q$);
SELECT pg_temp.expect_ok('QDP4 1 planned delivery', $q$
    UPDATE ordering.quote SET planned_delivery_batches = 1 WHERE id = md5('qa99qdp:quote')::uuid $q$);
SELECT pg_temp.expect_ok('QDP5 20 planned deliveries', $q$
    UPDATE ordering.quote SET planned_delivery_batches = 20 WHERE id = md5('qa99qdp:quote')::uuid $q$);
SELECT pg_temp.expect_ok('QDP6 the plan taken off again', $q$
    UPDATE ordering.quote SET planned_delivery_batches = NULL WHERE id = md5('qa99qdp:quote')::uuid $q$);

\echo '--- the delivery province: code and name, both or neither, never blank (ck_quote_delivery_province)'
SELECT pg_temp.expect_fail('QDP7 a province code without its name', $q$
    UPDATE ordering.quote SET delivery_province_code = '79' WHERE id = md5('qa99qdp:quote')::uuid $q$);
SELECT pg_temp.expect_fail('QDP8 a province name without its code', $q$
    UPDATE ordering.quote SET delivery_province_name = 'Thành phố Hồ Chí Minh' WHERE id = md5('qa99qdp:quote')::uuid $q$);
SELECT pg_temp.expect_fail('QDP9 a blank code beside a name', $q$
    UPDATE ordering.quote SET delivery_province_code = '  ', delivery_province_name = 'Thành phố Hồ Chí Minh'
     WHERE id = md5('qa99qdp:quote')::uuid $q$);
SELECT pg_temp.expect_fail('QDP10 a code beside a blank name', $q$
    UPDATE ordering.quote SET delivery_province_code = '79', delivery_province_name = ''
     WHERE id = md5('qa99qdp:quote')::uuid $q$);
SELECT pg_temp.expect_fail('QDP11 a code longer than 20 characters', $q$
    UPDATE ordering.quote SET delivery_province_code = repeat('7', 21), delivery_province_name = 'X'
     WHERE id = md5('qa99qdp:quote')::uuid $q$);
SELECT pg_temp.expect_ok('QDP12 a province code with its name, and a plan', $q$
    UPDATE ordering.quote SET delivery_province_code = '79', delivery_province_name = 'Thành phố Hồ Chí Minh',
           planned_delivery_batches = 3 WHERE id = md5('qa99qdp:quote')::uuid $q$);
SELECT pg_temp.expect_ok('QDP13 both taken off together', $q$
    UPDATE ordering.quote SET delivery_province_code = NULL, delivery_province_name = NULL
     WHERE id = md5('qa99qdp:quote')::uuid $q$);

ROLLBACK;
\echo 'PASS 99_quote_delivery_plan'
