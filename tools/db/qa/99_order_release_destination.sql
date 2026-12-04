-- =============================================================================
-- Where an order's last release sends its cartons (V20270222000000, decided 2026-12-04; kltn-docs 07 §4.1): DISPATCH,
-- or a STAGING area named with it. Needs the demo seed (any order, any user); rolled back.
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
END $$;

CREATE TEMP TABLE qa_release AS
SELECT (SELECT id FROM ordering.customer_order ORDER BY id LIMIT 1) AS order_id,
       (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS user_id;
DELETE FROM ordering.order_release_destination WHERE order_id = (SELECT order_id FROM qa_release);

SELECT pg_temp.expect_fail_by('RD1 STAGING without its area', 'ck_order_release_destination_staging', $q$
    INSERT INTO ordering.order_release_destination (order_id, destination, staging_location_code, chosen_at, chosen_by)
    SELECT order_id, 'STAGING', NULL, now(), user_id FROM qa_release $q$);
SELECT pg_temp.expect_fail_by('RD2 DISPATCH naming a staging area', 'ck_order_release_destination_staging', $q$
    INSERT INTO ordering.order_release_destination (order_id, destination, staging_location_code, chosen_at, chosen_by)
    SELECT order_id, 'DISPATCH', 'HCM-STG01', now(), user_id FROM qa_release $q$);
SELECT pg_temp.expect_fail_by('RD3 a destination that is neither', 'ck_order_release_destination_kind', $q$
    INSERT INTO ordering.order_release_destination (order_id, destination, staging_location_code, chosen_at, chosen_by)
    SELECT order_id, 'TRUCK', NULL, now(), user_id FROM qa_release $q$);
SELECT pg_temp.expect_fail_by('RD4 an order that does not exist', 'fk_order_release_destination_order', $q$
    INSERT INTO ordering.order_release_destination (order_id, destination, staging_location_code, chosen_at, chosen_by)
    SELECT gen_random_uuid(), 'DISPATCH', NULL, now(), user_id FROM qa_release $q$);
SELECT pg_temp.expect_fail_by('RD5 chosen by no user', 'fk_order_release_destination_chosen_by', $q$
    INSERT INTO ordering.order_release_destination (order_id, destination, staging_location_code, chosen_at, chosen_by)
    SELECT order_id, 'DISPATCH', NULL, now(), gen_random_uuid() FROM qa_release $q$);
SELECT pg_temp.expect_fail_by('RD5b a staging area no location has', 'fk_order_release_destination_staging', $q$
    INSERT INTO ordering.order_release_destination (order_id, destination, staging_location_code, chosen_at, chosen_by)
    SELECT order_id, 'STAGING', 'HCM-NOWHERE', now(), user_id FROM qa_release $q$);
SELECT pg_temp.expect_ok('RD6 a STAGING area named with it', $q$
    INSERT INTO ordering.order_release_destination (order_id, destination, staging_location_code, chosen_at, chosen_by)
    SELECT order_id, 'STAGING', 'HCM-STG01', now(), user_id FROM qa_release $q$);
SELECT pg_temp.expect_fail_by('RD7 a second row for the order', 'pk_order_release_destination', $q$
    INSERT INTO ordering.order_release_destination (order_id, destination, staging_location_code, chosen_at, chosen_by)
    SELECT order_id, 'DISPATCH', NULL, now(), user_id FROM qa_release $q$);

ROLLBACK;
\echo 'PASS 99_order_release_destination'
