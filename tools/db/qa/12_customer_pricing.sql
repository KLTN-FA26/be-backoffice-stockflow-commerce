-- =============================================================================
-- Customer groups (V20261017000600) and the customer status history (SCRUM-429 follow-up, V20261017000500). Customer
-- prices (SCRUM-428) were dropped by V20270420002200 (B2.4: a quote is priced from the SKU's cost and the margin bands,
-- never per customer): 99_customer_price_dropped.sql checks they are gone. Customer-group prices went with
-- V20261110000100 (5-3): 30_catalog_prices.sql checks they are gone. Needs the demo seed. Rolled back at the end.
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

\echo '--- customer status history (customer.customer_status_history)'
SELECT pg_temp.expect_fail('H1 reopening a closed customer without a reason', $q$
    INSERT INTO customer.customer_status_history (id, customer_id, from_status, to_status, changed_at)
    VALUES (gen_random_uuid(), 'c0000000-0000-4000-8000-000000000001', 'INACTIVE', 'ACTIVE', NOW()) $q$);
SELECT pg_temp.expect_fail('H2 a change to the same status', $q$
    INSERT INTO customer.customer_status_history (id, customer_id, from_status, to_status, changed_at)
    VALUES (gen_random_uuid(), 'c0000000-0000-4000-8000-000000000001', 'ACTIVE', 'ACTIVE', NOW()) $q$);
SELECT pg_temp.expect_fail('H3 a status outside the lifecycle', $q$
    INSERT INTO customer.customer_status_history (id, customer_id, from_status, to_status, changed_at)
    VALUES (gen_random_uuid(), 'c0000000-0000-4000-8000-000000000001', 'ACTIVE', 'SUSPENDED', NOW()) $q$);
SELECT pg_temp.expect_ok('H4 a reopening with its reason', $q$
    INSERT INTO customer.customer_status_history (id, customer_id, from_status, to_status, reason, changed_at)
    VALUES (gen_random_uuid(), 'c0000000-0000-4000-8000-000000000001', 'INACTIVE', 'ACTIVE', 'came back', NOW()) $q$);

\echo '--- customer groups (customer.segment, V20261017000600)'
INSERT INTO customer.segment (id, code, name, version, created_at)
VALUES (md5('qa:seg530')::uuid, 'QA-SEG-530', 'QA group', 0, NOW());
SELECT pg_temp.expect_fail('G7 a group code in lower case', $q$
    INSERT INTO customer.segment (id, code, name, version, created_at)
    VALUES (gen_random_uuid(), 'qa-lower', 'QA', 0, NOW()) $q$);
SELECT pg_temp.expect_fail('G8 a group without a name', $q$
    INSERT INTO customer.segment (id, code, name, version, created_at)
    VALUES (gen_random_uuid(), 'QA-BLANK', '  ', 0, NOW()) $q$);
SELECT pg_temp.expect_fail('G9 a second group with the same code', $q$
    INSERT INTO customer.segment (id, code, name, version, created_at)
    VALUES (gen_random_uuid(), 'QA-SEG-530', 'Again', 0, NOW()) $q$);

\echo '--- grants'
SELECT pg_temp.expect_ok('G10 customer-segments: admins manage, Sales reads, the warehouse manager nothing beyond reading (the coordinator role is retired, 5-7), Customer and warehouse nothing', $q$
    DO $d$ BEGIN
        IF EXISTS (SELECT 1 FROM identity.role_permission rp JOIN identity.app_role r ON r.id = rp.role_id
                   JOIN identity.permission p ON p.id = rp.permission_id
                   WHERE p.resource = 'customer-segments'
                     AND (r.code IN ('CUSTOMER', 'WAREHOUSE_STAFF')
                          OR (r.code IN ('SALES_STAFF', 'WAREHOUSE_MANAGER') AND p.action NOT IN ('READ', 'VIEW_PAGE'))))
        THEN RAISE EXCEPTION 'unexpected grant'; END IF;
        IF (SELECT count(*) FROM identity.role_permission rp JOIN identity.app_role r ON r.id = rp.role_id
            JOIN identity.permission p ON p.id = rp.permission_id
            WHERE p.resource = 'customer-segments' AND p.action = 'UPDATE'
              AND r.code IN ('SALES_MANAGER', 'SYSTEM_ADMIN')) <> 2
        THEN RAISE EXCEPTION 'an administrator cannot assign groups'; END IF;
    END $d$ $q$);

ROLLBACK;
\echo 'PASS 10_customer_pricing'
