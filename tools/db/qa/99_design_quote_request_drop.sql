-- =============================================================================
-- A quote is asked only over a design project (V20270205000100, owner decision 2026-12-01): a single design's quote
-- request (design.design_quote_request) is gone with everything that pointed at it - no table to write it to, no
-- function that names it, no open chat card of one, no publication of its events waiting. The Vietnam-day rule on the
-- day wanted, which 01 checked on the dropped table, is checked here on the project's request. Builds its own project
-- on a demo customer; rolled back.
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

\echo '--- the single design''s quote request is gone'
SELECT pg_temp.expect_true('DQ1 no table design.design_quote_request',
    to_regclass('design.design_quote_request') IS NULL);
SELECT pg_temp.expect_true('DQ2 no SQL function body names it',
    NOT EXISTS (SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                 WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
                   AND p.prosrc ~ 'design_quote_request\M'));
SELECT pg_temp.expect_true('DQ3 no view names it',
    NOT EXISTS (SELECT 1 FROM pg_views WHERE schemaname NOT IN ('pg_catalog', 'information_schema')
                   AND definition ~ 'design_quote_request\M'));
SELECT pg_temp.expect_fail('DQ4 a quote request of a single design', $q$
    INSERT INTO design.design_quote_request (id, draft_id, requested_by, cartons, status, created_at)
    SELECT gen_random_uuid(), d.id, d.owner_user_id, 1, 'OPEN', NOW()
      FROM design.design_draft d WHERE d.status = 'APPROVED' ORDER BY d.id LIMIT 1 $q$);
SELECT pg_temp.expect_true('DQ5 no open quote request card of a single design',
    NOT EXISTS (SELECT 1 FROM chat.message
                 WHERE card_kind = 'QUOTE_REQUEST' AND card_payload ->> 'scope' = 'DESIGN' AND card_state = 'OPEN'));
SELECT pg_temp.expect_true('DQ6 no publication of its events waits to be delivered',
    NOT EXISTS (SELECT 1 FROM event_publication
                 WHERE completion_date IS NULL
                   AND event_type IN ('com.stockflow.contracts.DesignQuoteRequested',
                                      'com.stockflow.contracts.DesignQuoteRequestClosed')));
SELECT pg_temp.expect_true('DQ7 no waiting DesignReviewed still carries the request it named',
    NOT EXISTS (SELECT 1 FROM event_publication
                 WHERE completion_date IS NULL AND event_type = 'com.stockflow.contracts.DesignReviewed'
                   AND serialized_event LIKE '%"openQuoteRequestId":%'));

\echo '--- the day wanted on a project''s request is a Vietnam day'
-- A project of a demo customer, owned by its account.
CREATE TEMP TABLE qa_who ON COMMIT DROP AS
SELECT c.id AS customer_id, u.id AS user_id
  FROM customer.customer c
  JOIN identity.app_user u ON u.id = c.user_id
 ORDER BY c.id
 LIMIT 1;

SELECT pg_temp.expect_true('DQ8 a demo customer with a user to own the project', (SELECT count(*) = 1 FROM qa_who));

INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, version, created_at)
SELECT md5('qa:quote-drop:project')::uuid, customer_id, user_id, 'QA quote by project', 'ACTIVE', 0, NOW() FROM qa_who;

-- 18:00 UTC on 8 November is 01:00 on 9 November in Vietnam: the day it was asked is the 9th.
SELECT pg_temp.expect_fail('DQ9 a project quote request wanting delivery before the day it was asked, in Vietnam', $q$
    INSERT INTO design.design_project_quote_request (id, project_id, requested_by, desired_delivery_date, status,
                                                     version, created_at)
    SELECT gen_random_uuid(), md5('qa:quote-drop:project')::uuid, user_id, DATE '2026-11-08', 'OPEN', 0,
           TIMESTAMPTZ '2026-11-08 18:00Z'
      FROM qa_who $q$);
SELECT pg_temp.expect_ok('DQ10 a project quote request wanting delivery the day it was asked', $q$
    INSERT INTO design.design_project_quote_request (id, project_id, requested_by, desired_delivery_date, status,
                                                     version, created_at)
    SELECT md5('qa:quote-drop:request')::uuid, md5('qa:quote-drop:project')::uuid, user_id, DATE '2026-11-09', 'OPEN',
           0, TIMESTAMPTZ '2026-11-08 18:00Z'
      FROM qa_who $q$);

ROLLBACK;
