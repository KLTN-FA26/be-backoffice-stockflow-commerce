-- =============================================================================
-- The print methods a producer can do (V20270412000100, task 3.5; data design c16 and f "99_producer_print_methods").
-- Needs the demo seed (producer DEMO-INDN) and the starting print methods; rolled back.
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
END $$;

CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

SELECT pg_temp.expect_ok('P0 the demo producer declares screen printing', $q$
    INSERT INTO ordering.producer_print_method (producer_id, print_method_id)
    VALUES (md5('demo:history:producer:INDN')::uuid, md5('print-method:SCREEN')::uuid) $q$);
SELECT pg_temp.expect_fail('P1 the same method twice for one producer', $q$
    INSERT INTO ordering.producer_print_method (producer_id, print_method_id)
    VALUES (md5('demo:history:producer:INDN')::uuid, md5('print-method:SCREEN')::uuid) $q$);
SELECT pg_temp.expect_fail('P2 a print method that does not exist', $q$
    INSERT INTO ordering.producer_print_method (producer_id, print_method_id)
    VALUES (md5('demo:history:producer:INDN')::uuid, md5('qa:no-such-method')::uuid) $q$);
SELECT pg_temp.expect_fail('P2b a producer that does not exist', $q$
    INSERT INTO ordering.producer_print_method (producer_id, print_method_id)
    VALUES (md5('qa:no-such-producer')::uuid, md5('print-method:SCREEN')::uuid) $q$);
SELECT pg_temp.expect_fail('P2c no method at all', $q$
    INSERT INTO ordering.producer_print_method (producer_id, print_method_id)
    VALUES (md5('demo:history:producer:INDN')::uuid, NULL) $q$);
SELECT pg_temp.expect_fail('P3 deleting a print method a producer declares', $q$
    DELETE FROM product.print_methods WHERE id = md5('print-method:SCREEN')::uuid $q$);
SELECT pg_temp.expect_ok('P4 a producer declaring nothing is still written', $q$
    INSERT INTO ordering.producer (id, code, name, channel, standard_lead_days, status, version, created_at)
    VALUES (md5('qa:producer:none')::uuid, 'QA-NONE', 'QA producer', 'PDF', 14, 'ACTIVE', 0, now()) $q$);
SELECT pg_temp.expect_true('P4b ... and declares no method',
    NOT EXISTS (SELECT 1 FROM ordering.producer_print_method WHERE producer_id = md5('qa:producer:none')::uuid));
SELECT pg_temp.expect_ok('P5 it declares offset', $q$
    INSERT INTO ordering.producer_print_method (producer_id, print_method_id)
    VALUES (md5('qa:producer:none')::uuid, md5('print-method:OFFSET')::uuid) $q$);
SELECT pg_temp.expect_ok('P5a a producer gone takes its declarations with it', $q$
    DELETE FROM ordering.producer WHERE id = md5('qa:producer:none')::uuid $q$);
SELECT pg_temp.expect_true('P5b ... no declaration of it is left',
    NOT EXISTS (SELECT 1 FROM ordering.producer_print_method WHERE producer_id = md5('qa:producer:none')::uuid));

ROLLBACK;
\echo 'PASS 99_producer_print_methods'
