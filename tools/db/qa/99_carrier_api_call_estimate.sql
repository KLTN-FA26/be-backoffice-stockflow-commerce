-- =============================================================================
-- The carrier call log takes ESTIMATE (09 BR-30, V20270201000500) and still refuses an unknown operation. Needs the
-- demo seed (a carrier); rolled back.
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

SELECT pg_temp.expect_ok('E1 an estimate call is logged', $q$
    INSERT INTO fulfillment.carrier_api_call (id, carrier_id, operation, outcome, http_status, request_body,
                                              response_body, duration_ms, called_at, version, created_at, created_by)
    SELECT gen_random_uuid(), (SELECT id FROM fulfillment.carrier ORDER BY id LIMIT 1), 'ESTIMATE', 'OK', 200,
           '{"services":[{"_id":"HAN-TRUCK-1000","requests":[]}]}', '[]', 120, NOW(), 0, NOW(), 'qa' $q$);
SELECT pg_temp.expect_ok('E2 an estimate that got no answer is logged', $q$
    INSERT INTO fulfillment.carrier_api_call (id, carrier_id, operation, outcome, http_status, duration_ms, called_at,
                                              version, created_at, created_by)
    SELECT gen_random_uuid(), (SELECT id FROM fulfillment.carrier ORDER BY id LIMIT 1), 'ESTIMATE', 'NO_ANSWER',
           NULL, 5000, NOW(), 0, NOW(), 'qa' $q$);
SELECT pg_temp.expect_fail('E3 an operation nobody makes', $q$
    INSERT INTO fulfillment.carrier_api_call (id, carrier_id, operation, outcome, http_status, duration_ms, called_at,
                                              version, created_at, created_by)
    SELECT gen_random_uuid(), (SELECT id FROM fulfillment.carrier ORDER BY id LIMIT 1), 'QUOTE', 'OK', 200, 1, NOW(),
           0, NOW(), 'qa' $q$);

ROLLBACK;
\echo 'PASS 99_carrier_api_call_estimate'
