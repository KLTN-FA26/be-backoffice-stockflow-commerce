-- =============================================================================
-- A print method's minimum order quantity and lead time, and a warehouse's own for a method it declares
-- (V20270415000100, V20270415000110). Needs the demo seed (warehouse HCM) and the starting print methods; rolled
-- back.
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

CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

\echo '--- print_methods: minimum order quantity and lead time'
SELECT pg_temp.expect_true('T0 the four starting methods carry their starting values',
    (SELECT count(*) FROM product.print_methods
      WHERE (code, min_order_quantity, lead_time_days) IN (('SCREEN', 1000, 5), ('FLEXO', 5000, 7),
                                                          ('DRY_OFFSET', 10000, 10), ('OFFSET', 10000, 10))) = 4);
SELECT pg_temp.expect_fail('T1 a minimum of 0 pieces (ck_print_methods_min_order_quantity)', $q$
    UPDATE product.print_methods SET min_order_quantity = 0 WHERE code = 'SCREEN' $q$);
SELECT pg_temp.expect_fail('T1b a negative minimum (ck_print_methods_min_order_quantity)', $q$
    UPDATE product.print_methods SET min_order_quantity = -1 WHERE code = 'SCREEN' $q$);
SELECT pg_temp.expect_fail('T2 a lead time of 0 days (ck_print_methods_lead_time_days)', $q$
    UPDATE product.print_methods SET lead_time_days = 0 WHERE code = 'SCREEN' $q$);
SELECT pg_temp.expect_fail('T2b a lead time over a year (ck_print_methods_lead_time_days)', $q$
    UPDATE product.print_methods SET lead_time_days = 366 WHERE code = 'SCREEN' $q$);
SELECT pg_temp.expect_ok('T3 the bounds themselves: 1 piece, 365 days', $q$
    UPDATE product.print_methods SET min_order_quantity = 1, lead_time_days = 365 WHERE code = 'SCREEN' $q$);
SELECT pg_temp.expect_ok('T3b not declared: both NULL', $q$
    UPDATE product.print_methods SET min_order_quantity = NULL, lead_time_days = NULL WHERE code = 'SCREEN' $q$);

\echo '--- workshop_print_method: a workshop''s own figures'
DELETE FROM ordering.workshop_print_method WHERE workshop_id = (SELECT k.id FROM ordering.workshop k WHERE k.warehouse_id = md5('demo:wh:HCM')::uuid);
SELECT pg_temp.expect_fail('T4 a workshop''s minimum of 0 (ck_workshop_print_method_min_order_quantity)', $q$
    INSERT INTO ordering.workshop_print_method (workshop_id, print_method_id, min_order_quantity)
    VALUES ((SELECT k.id FROM ordering.workshop k WHERE k.warehouse_id = md5('demo:wh:HCM')::uuid), md5('print-method:FLEXO')::uuid, 0) $q$);
SELECT pg_temp.expect_fail('T5 a workshop''s lead time of 0 (ck_workshop_print_method_lead_time_days)', $q$
    INSERT INTO ordering.workshop_print_method (workshop_id, print_method_id, lead_time_days)
    VALUES ((SELECT k.id FROM ordering.workshop k WHERE k.warehouse_id = md5('demo:wh:HCM')::uuid), md5('print-method:FLEXO')::uuid, 0) $q$);
SELECT pg_temp.expect_fail('T5b a workshop''s lead time over a year (ck_workshop_print_method_lead_time_days)', $q$
    INSERT INTO ordering.workshop_print_method (workshop_id, print_method_id, lead_time_days)
    VALUES ((SELECT k.id FROM ordering.workshop k WHERE k.warehouse_id = md5('demo:wh:HCM')::uuid), md5('print-method:FLEXO')::uuid, 366) $q$);
SELECT pg_temp.expect_ok('T6 a workshop states nothing: the method''s figures', $q$
    INSERT INTO ordering.workshop_print_method (workshop_id, print_method_id)
    VALUES ((SELECT k.id FROM ordering.workshop k WHERE k.warehouse_id = md5('demo:wh:HCM')::uuid), md5('print-method:FLEXO')::uuid) $q$);
SELECT pg_temp.expect_ok('T7 ... or its own', $q$
    UPDATE ordering.workshop_print_method SET min_order_quantity = 3000, lead_time_days = 6
     WHERE workshop_id = (SELECT k.id FROM ordering.workshop k WHERE k.warehouse_id = md5('demo:wh:HCM')::uuid) AND print_method_id = md5('print-method:FLEXO')::uuid $q$);

ROLLBACK;
\echo 'PASS 99_print_method_terms'
