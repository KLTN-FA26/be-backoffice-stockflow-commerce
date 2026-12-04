-- =============================================================================
-- Adversarial checks + happy paths: a project quote request names its delivery address (flow audit 2026-12-03 §3,
-- V20270301000300) - ck_design_project_quote_request_address_key, uk_design_project_quote_request_open_address,
-- tg_design_project_quote_request_address, fk_design_project_quote_request_address (ON DELETE SET NULL). Each refusal
-- names the rule. Needs the demo seed: two customers and a user. Rolled back at the end.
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

CREATE TEMP TABLE qa_who AS
SELECT (SELECT id FROM customer.customer ORDER BY id LIMIT 1)          AS mine,
       (SELECT id FROM customer.customer ORDER BY id OFFSET 1 LIMIT 1) AS other,
       (SELECT id FROM identity.app_user ORDER BY id LIMIT 1)          AS person;

INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
SELECT md5('qa:qra:project')::uuid, mine, person, 'QA dia chi giao', 'ACTIVE', NOW() FROM qa_who;

INSERT INTO customer.address (id, customer_id, type, recipient_name, phone, line1, ward, ward_code, province,
                              province_code, is_default, created_at)
SELECT md5('qa:qra:' || label)::uuid, owner, kind, 'Nguyen Van An', '0901234567', '1 Le Loi', 'Phuong Ben Nghe',
       '26734', 'TP HCM', '79', false, NOW()
  FROM qa_who, LATERAL (VALUES ('home', mine, 'SHIPPING'), ('site', mine, 'SHIPPING'),
                               ('billing', mine, 'BILLING'), ('foreign', other, 'SHIPPING')) a(label, owner, kind);

CREATE FUNCTION pg_temp.ask(label TEXT, address TEXT, key TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$INSERT INTO design.design_project_quote_request (id, project_id, requested_by, version, created_at,
                                                               delivery_address_id, address_key)
                     SELECT md5(%L)::uuid, md5('qa:qra:project')::uuid, person, 0, NOW(), %s, %s FROM qa_who$f$,
                  'qa:qra:req:' || label, address, key)
$$;

\echo '--- only a SHIPPING address of the project''s customer, and it is the key'
SELECT pg_temp.expect_fail_by('QRA1 a BILLING address', 'tg_design_project_quote_request_address',
    pg_temp.ask('billing', $$md5('qa:qra:billing')::uuid$$, $$md5('qa:qra:billing')::uuid$$));
SELECT pg_temp.expect_fail_by('QRA2 another customer''s address', 'tg_design_project_quote_request_address',
    pg_temp.ask('foreign', $$md5('qa:qra:foreign')::uuid$$, $$md5('qa:qra:foreign')::uuid$$));
SELECT pg_temp.expect_fail_by('QRA3 an address that is not the key', 'ck_design_project_quote_request_address_key',
    pg_temp.ask('mismatch', $$md5('qa:qra:home')::uuid$$, $$md5('qa:qra:site')::uuid$$));
SELECT pg_temp.expect_fail_by('QRA4 no address but a key that is not the zero UUID',
    'tg_design_project_quote_request_address', pg_temp.ask('keyonly', 'NULL', $$md5('qa:qra:home')::uuid$$));

\echo '--- one OPEN request per project and address'
SELECT pg_temp.expect_ok('QRA5 a request at home',
    pg_temp.ask('home', $$md5('qa:qra:home')::uuid$$, $$md5('qa:qra:home')::uuid$$));
SELECT pg_temp.expect_ok('QRA6 a second request of the project, at the site',
    pg_temp.ask('site', $$md5('qa:qra:site')::uuid$$, $$md5('qa:qra:site')::uuid$$));
SELECT pg_temp.expect_ok('QRA7 a third, with no address',
    pg_temp.ask('none', 'NULL', $$'00000000-0000-0000-0000-000000000000'::uuid$$));
SELECT pg_temp.expect_fail_by('QRA8 a second OPEN request at home', 'uk_design_project_quote_request_open_address',
    pg_temp.ask('home2', $$md5('qa:qra:home')::uuid$$, $$md5('qa:qra:home')::uuid$$));
SELECT pg_temp.expect_fail_by('QRA9 a second OPEN request with no address',
    'uk_design_project_quote_request_open_address',
    pg_temp.ask('none2', 'NULL', $$'00000000-0000-0000-0000-000000000000'::uuid$$));

\echo '--- the request keeps the address it was asked for'
SELECT pg_temp.expect_fail_by('QRA10 the address changed', 'tg_design_project_quote_request_address', $q$
    UPDATE design.design_project_quote_request SET delivery_address_id = md5('qa:qra:site')::uuid,
           address_key = md5('qa:qra:site')::uuid WHERE id = md5('qa:qra:req:home')::uuid $q$);
SELECT pg_temp.expect_fail_by('QRA11 the key changed', 'tg_design_project_quote_request_address', $q$
    UPDATE design.design_project_quote_request SET address_key = md5('qa:qra:other')::uuid
     WHERE id = md5('qa:qra:req:none')::uuid $q$);
SELECT pg_temp.expect_fail_by('QRA12 an address given later to a request asked with none',
    'tg_design_project_quote_request_address', $q$
    UPDATE design.design_project_quote_request SET delivery_address_id = md5('qa:qra:home')::uuid
     WHERE id = md5('qa:qra:req:none')::uuid $q$);

\echo '--- deleting the address from the book never fails; the request stays open on its key'
SELECT pg_temp.expect_ok('QRA13 the site deleted while its request is open', $q$
    DELETE FROM customer.address WHERE id = md5('qa:qra:site')::uuid $q$);
SELECT pg_temp.expect_ok('QRA14 the request kept its key, open, with no address', $q$
    DO $d$ BEGIN
        IF NOT EXISTS (SELECT 1 FROM design.design_project_quote_request
                        WHERE id = md5('qa:qra:req:site')::uuid AND status = 'OPEN' AND delivery_address_id IS NULL
                          AND address_key = md5('qa:qra:site')::uuid) THEN
            RAISE EXCEPTION 'the request lost its key or its status';
        END IF;
    END $d$ $q$);
SELECT pg_temp.expect_ok('QRA15 the home address deleted too: two address-less requests, two keys', $q$
    DELETE FROM customer.address WHERE id = md5('qa:qra:home')::uuid $q$);
SELECT pg_temp.expect_ok('QRA16 a closed request leaves its address for a new one', $q$
    UPDATE design.design_project_quote_request SET status = 'CLOSED', closed_at = NOW(),
           closed_by = (SELECT person FROM qa_who) WHERE id = md5('qa:qra:req:none')::uuid $q$);
SELECT pg_temp.expect_ok('QRA17 a new request with no address once the last one closed',
    pg_temp.ask('none3', 'NULL', $$'00000000-0000-0000-0000-000000000000'::uuid$$));

ROLLBACK;
