-- =============================================================================
-- Customer contacts (V20270422000202): a name, reachable, exactly one primary while any.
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

INSERT INTO customer.customer (id, full_name, email, status, version, created_at)
VALUES (md5('qa:contact:c1')::uuid, 'QA Contact Co', 'qa.contact.co@example.test', 'ACTIVE', 0, NOW());

\echo '--- customer contacts (customer.customer_contact)'
SELECT pg_temp.expect_ok('C1 a first contact, primary', $q$
    INSERT INTO customer.customer_contact (id, customer_id, full_name, phone, is_primary)
    VALUES (md5('qa:contact:k1')::uuid, md5('qa:contact:c1')::uuid, 'Nguyen Van An', '0901234567', true) $q$);
SELECT pg_temp.expect_fail('C2 a second primary', $q$
    INSERT INTO customer.customer_contact (id, customer_id, full_name, email, is_primary)
    VALUES (gen_random_uuid(), md5('qa:contact:c1')::uuid, 'Tran Thi Binh', 'binh@example.test', true) $q$);
SELECT pg_temp.expect_fail('C3 no primary left at commit', $q$
    UPDATE customer.customer_contact SET is_primary = false WHERE id = md5('qa:contact:k1')::uuid $q$);
SELECT pg_temp.expect_fail('C4 a first contact that is not primary', $q$
    INSERT INTO customer.customer (id, full_name, email, status, version, created_at)
    VALUES (md5('qa:contact:c2')::uuid, 'QA Second Co', 'qa.second.co@example.test', 'ACTIVE', 0, NOW());
    INSERT INTO customer.customer_contact (id, customer_id, full_name, phone, is_primary)
    VALUES (gen_random_uuid(), md5('qa:contact:c2')::uuid, 'Le Van Cuong', '0901234568', false) $q$);
SELECT pg_temp.expect_fail('C5 a contact with neither phone nor e-mail', $q$
    INSERT INTO customer.customer_contact (id, customer_id, full_name, is_primary)
    VALUES (gen_random_uuid(), md5('qa:contact:c1')::uuid, 'Nobody', false) $q$);
SELECT pg_temp.expect_fail('C6 a blank name', $q$
    INSERT INTO customer.customer_contact (id, customer_id, full_name, phone, is_primary)
    VALUES (gen_random_uuid(), md5('qa:contact:c1')::uuid, '   ', '0901234569', false) $q$);
SELECT pg_temp.expect_fail('C7 a phone that is not one', $q$
    INSERT INTO customer.customer_contact (id, customer_id, full_name, phone, is_primary)
    VALUES (gen_random_uuid(), md5('qa:contact:c1')::uuid, 'Pham D', 'call me', false) $q$);
SELECT pg_temp.expect_fail('C8 an e-mail that is not one', $q$
    INSERT INTO customer.customer_contact (id, customer_id, full_name, email, is_primary)
    VALUES (gen_random_uuid(), md5('qa:contact:c1')::uuid, 'Pham D', 'not-an-address', false) $q$);
SELECT pg_temp.expect_fail('C9 a blank job title', $q$
    INSERT INTO customer.customer_contact (id, customer_id, full_name, phone, job_title, is_primary)
    VALUES (gen_random_uuid(), md5('qa:contact:c1')::uuid, 'Pham D', '0901234569', ' ', false) $q$);
SELECT pg_temp.expect_fail('C10 removing the primary while another stays', $q$
    INSERT INTO customer.customer_contact (id, customer_id, full_name, email, is_primary)
    VALUES (md5('qa:contact:k2')::uuid, md5('qa:contact:c1')::uuid, 'Tran Thi Binh', 'binh@example.test', false);
    DELETE FROM customer.customer_contact WHERE id = md5('qa:contact:k1')::uuid $q$);
SELECT pg_temp.expect_ok('C11 the mark moved in one transaction', $q$
    INSERT INTO customer.customer_contact (id, customer_id, full_name, email, is_primary)
    VALUES (md5('qa:contact:k3')::uuid, md5('qa:contact:c1')::uuid, 'Do Van E', 'e@example.test', false);
    UPDATE customer.customer_contact SET is_primary = false WHERE id = md5('qa:contact:k1')::uuid;
    UPDATE customer.customer_contact SET is_primary = true WHERE id = md5('qa:contact:k3')::uuid $q$);
SELECT pg_temp.expect_ok('C12 the last contact removed', $q$
    DELETE FROM customer.customer_contact WHERE customer_id = md5('qa:contact:c1')::uuid $q$);
SELECT pg_temp.expect_fail('C13 a contact of no customer', $q$
    INSERT INTO customer.customer_contact (id, customer_id, full_name, phone, is_primary)
    VALUES (gen_random_uuid(), gen_random_uuid(), 'Ghost', '0901234567', true) $q$);

\echo '--- the demo customers each start with one primary contact'
SELECT pg_temp.expect_ok('C14 no customer with contacts lacks exactly one primary', $q$
    DO $d$ BEGIN
        IF EXISTS (SELECT 1 FROM customer.customer_contact GROUP BY customer_id
                   HAVING count(*) FILTER (WHERE is_primary) <> 1)
        THEN RAISE EXCEPTION 'a customer without exactly one primary'; END IF;
    END $d$ $q$);

ROLLBACK;
\echo 'PASS 99_customer_contact'
