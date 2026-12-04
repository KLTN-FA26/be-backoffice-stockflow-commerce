-- =============================================================================
-- Adversarial checks + happy paths: the delivery dates a customer suggests for several deliveries (plan 2 of
-- 2026-12-04, section C; V20270314000100) - ck_dpqr_desired_dates on design.design_project_quote_request and
-- ck_quote_suggested_delivery_dates on ordering.quote. Each refusal names the rule. Needs the demo seed: a customer, a
-- user and a quote. Rolled back at the end.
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

CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

CREATE TEMP TABLE qa_who AS
SELECT (SELECT id FROM customer.customer ORDER BY id LIMIT 1)  AS mine,
       (SELECT id FROM identity.app_user ORDER BY id LIMIT 1)  AS person,
       (SELECT id FROM ordering.quote ORDER BY id LIMIT 1)     AS quote,
       (NOW() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date           AS today;

INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
SELECT md5('qa:qdd:project')::uuid, mine, person, 'QA ngay giao', 'ACTIVE', NOW() FROM qa_who;

-- A request asked with no address, its first date and its dates as given.
CREATE FUNCTION pg_temp.ask(label TEXT, first_date TEXT, dates TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$INSERT INTO design.design_project_quote_request (id, project_id, requested_by, version, created_at,
                                                               address_key, desired_delivery_date,
                                                               desired_delivery_dates)
                     SELECT md5(%L)::uuid, md5('qa:qdd:project')::uuid, person, 0, NOW(),
                            '00000000-0000-0000-0000-000000000000'::uuid, %s, %s FROM qa_who$f$,
                  'qa:qdd:req:' || label, first_date, dates)
$$;

\echo '--- a request: the dates ascending, at most 20, the first one its date'
SELECT pg_temp.expect_ok('QDD1 a request with one date and no list',
    pg_temp.ask('one', 'today + 3', $$'{}'$$));
SELECT pg_temp.expect_true('QDD2 ... the list is empty by default',
    (SELECT cardinality(desired_delivery_dates) = 0 FROM design.design_project_quote_request
      WHERE id = md5('qa:qdd:req:one')::uuid));
SELECT pg_temp.expect_ok('QDD3 the dates of three deliveries, the first being the date', $q$
    UPDATE design.design_project_quote_request
       SET desired_delivery_dates = ARRAY[today + 3, today + 10, today + 20]
      FROM qa_who WHERE id = md5('qa:qdd:req:one')::uuid $q$);
SELECT pg_temp.expect_fail_by('QDD4 a first date that is not the date', 'ck_dpqr_desired_dates', $q$
    UPDATE design.design_project_quote_request
       SET desired_delivery_dates = ARRAY[today + 4, today + 10]
      FROM qa_who WHERE id = md5('qa:qdd:req:one')::uuid $q$);
SELECT pg_temp.expect_fail_by('QDD5 dates out of order', 'ck_dpqr_desired_dates', $q$
    UPDATE design.design_project_quote_request
       SET desired_delivery_dates = ARRAY[today + 3, today + 20, today + 10]
      FROM qa_who WHERE id = md5('qa:qdd:req:one')::uuid $q$);
SELECT pg_temp.expect_fail_by('QDD6 a date twice', 'ck_dpqr_desired_dates', $q$
    UPDATE design.design_project_quote_request
       SET desired_delivery_dates = ARRAY[today + 3, today + 10, today + 10]
      FROM qa_who WHERE id = md5('qa:qdd:req:one')::uuid $q$);
SELECT pg_temp.expect_fail_by('QDD7 a missing date', 'ck_dpqr_desired_dates', $q$
    UPDATE design.design_project_quote_request
       SET desired_delivery_dates = ARRAY[today + 3, NULL, today + 10]::date[]
      FROM qa_who WHERE id = md5('qa:qdd:req:one')::uuid $q$);
SELECT pg_temp.expect_fail_by('QDD8 twenty-one dates', 'ck_dpqr_desired_dates', $q$
    UPDATE design.design_project_quote_request
       SET desired_delivery_dates = ARRAY(SELECT today + 3 + n FROM generate_series(0, 20) n)
      FROM qa_who WHERE id = md5('qa:qdd:req:one')::uuid $q$);
SELECT pg_temp.expect_ok('QDD9 exactly twenty dates', $q$
    UPDATE design.design_project_quote_request
       SET desired_delivery_dates = ARRAY(SELECT today + 3 + n FROM generate_series(0, 19) n)
      FROM qa_who WHERE id = md5('qa:qdd:req:one')::uuid $q$);
SELECT pg_temp.expect_fail_by('QDD10 dates with no date', 'ck_dpqr_desired_dates', $q$
    UPDATE design.design_project_quote_request
       SET desired_delivery_date = NULL FROM qa_who WHERE id = md5('qa:qdd:req:one')::uuid $q$);
SELECT pg_temp.expect_fail_by('QDD11 a two-dimensional array', 'ck_dpqr_desired_dates', $q$
    UPDATE design.design_project_quote_request
       SET desired_delivery_dates = ARRAY[ARRAY[today + 3, today + 4]]
      FROM qa_who WHERE id = md5('qa:qdd:req:one')::uuid $q$);
SELECT pg_temp.expect_fail_by('QDD12 no list at all', 'desired_delivery_dates', $q$
    UPDATE design.design_project_quote_request
       SET desired_delivery_dates = NULL WHERE id = md5('qa:qdd:req:one')::uuid $q$);
SELECT pg_temp.expect_ok('QDD13 back to one date: an empty list', $q$
    UPDATE design.design_project_quote_request
       SET desired_delivery_dates = '{}', desired_delivery_date = NULL WHERE id = md5('qa:qdd:req:one')::uuid $q$);

\echo '--- a quote: what its requests suggested, ascending, at most 20, no rule on its own date'
SELECT pg_temp.expect_ok('QDD14 a quote keeps the dates suggested', $q$
    UPDATE ordering.quote SET suggested_delivery_dates = ARRAY[today + 5, today + 9]
      FROM qa_who WHERE id = qa_who.quote $q$);
SELECT pg_temp.expect_fail_by('QDD15 out of order', 'ck_quote_suggested_delivery_dates', $q$
    UPDATE ordering.quote SET suggested_delivery_dates = ARRAY[today + 9, today + 5]
      FROM qa_who WHERE id = qa_who.quote $q$);
SELECT pg_temp.expect_fail_by('QDD16 a date twice', 'ck_quote_suggested_delivery_dates', $q$
    UPDATE ordering.quote SET suggested_delivery_dates = ARRAY[today + 5, today + 5]
      FROM qa_who WHERE id = qa_who.quote $q$);
SELECT pg_temp.expect_fail_by('QDD17 twenty-one dates', 'ck_quote_suggested_delivery_dates', $q$
    UPDATE ordering.quote SET suggested_delivery_dates = ARRAY(SELECT today + n FROM generate_series(0, 20) n)
      FROM qa_who WHERE id = qa_who.quote $q$);
SELECT pg_temp.expect_fail_by('QDD18 a missing date', 'ck_quote_suggested_delivery_dates', $q$
    UPDATE ordering.quote SET suggested_delivery_dates = ARRAY[today + 5, NULL]::date[]
      FROM qa_who WHERE id = qa_who.quote $q$);
SELECT pg_temp.expect_true('QDD19 every quote of the seed starts with none',
    NOT EXISTS (SELECT 1 FROM ordering.quote q, qa_who
                 WHERE q.id <> qa_who.quote AND cardinality(q.suggested_delivery_dates) > 0));

ROLLBACK;
\echo 'PASS 99_quote_request_delivery_dates'
